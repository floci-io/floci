// Floci's CloudFront Functions runtime, run inside a disposable Node sidecar container.
//
// Protocol (JSON over HTTP, one request per function call):
//   GET  /health  -> {"ok":true,"runtime":"<node version>"}
//   POST /run     <- {"code":"<function source>","event":{...},"timeoutMs":<number>}
//                 -> {"ok":true,"result":<json>}
//                 -> {"ok":false,"error":{"message","stack"}}
//
// Each invocation runs in its own worker thread with a fresh vm context, bounded by one deadline
// that covers compiling the code, calling the handler, awaiting its promise and serializing the
// result. A call that reaches the deadline is terminated with its worker. The container is
// disposable and the in-container vm is not a security boundary.
import http from 'node:http';
import vm from 'node:vm';
import crypto from 'node:crypto';
import querystring from 'node:querystring';
import { Buffer } from 'node:buffer';
import { TextDecoder as NodeTextDecoder } from 'node:util';
import { Worker, isMainThread, parentPort, workerData } from 'node:worker_threads';

const PORT = Number(process.env.FLOCI_CLOUDFRONT_FUNCTIONS_PORT || 4600);
const MAX_BODY_BYTES = 5 * 1024 * 1024;
const CRYPTO_ALGORITHMS = new Set(['md5', 'sha1', 'sha256']);
const DIGEST_ENCODINGS = new Set(['hex', 'base64', 'base64url']);

function createConsole() {
  const forward = (method) => (...args) => {
    const target = typeof console[method] === 'function' ? console[method] : console.log;
    target.apply(console, args);
  };
  return {
    log: forward('log'),
    info: forward('info'),
    warn: forward('warn'),
    error: forward('error'),
    debug: forward('debug'),
  };
}

function createCryptoModule() {
  const normalizeAlgorithm = (algorithm) => {
    if (typeof algorithm !== 'string' || !CRYPTO_ALGORITHMS.has(algorithm.toLowerCase())) {
      throw new Error('Unsupported algorithm: ' + algorithm);
    }
    return algorithm.toLowerCase();
  };
  const wrapper = (digest) => {
    const handle = {
      update(data) {
        digest.update(data);
        return handle;
      },
      digest(encoding) {
        if (encoding === undefined || encoding === null) {
          return digest.digest();
        }
        if (typeof encoding !== 'string' || !DIGEST_ENCODINGS.has(encoding)) {
          throw new Error('Unsupported digest encoding: ' + encoding);
        }
        return digest.digest(encoding);
      },
    };
    return handle;
  };
  return {
    createHash(algorithm) {
      return wrapper(crypto.createHash(normalizeAlgorithm(algorithm)));
    },
    createHmac(algorithm, key) {
      return wrapper(crypto.createHmac(normalizeAlgorithm(algorithm), key));
    },
  };
}

function createQueryStringModule() {
  return {
    escape: (value) => querystring.escape(value),
    unescape: (value) => querystring.unescape(value),
    parse: (value, separator, equal, options) => querystring.parse(value, separator, equal, options),
    decode: (value, separator, equal, options) => querystring.decode(value, separator, equal, options),
    stringify: (value, separator, equal, options) => querystring.stringify(value, separator, equal, options),
    encode: (value, separator, equal, options) => querystring.encode(value, separator, equal, options),
  };
}

function createRequire() {
  const modules = {
    crypto: createCryptoModule(),
    querystring: createQueryStringModule(),
    buffer: { Buffer },
  };
  return (name) => {
    if (Object.prototype.hasOwnProperty.call(modules, name)) {
      return modules[name];
    }
    throw new Error("Cannot find module '" + name + "'");
  };
}

function utf8Encode(value) {
  return Array.from(Buffer.from(String(value), 'utf8'));
}

function utf8Decode(bytes, fatal, ignoreBOM) {
  return new NodeTextDecoder('utf-8', { fatal, ignoreBOM }).decode(Buffer.from(bytes));
}

function decodeBase64(value) {
  return Buffer.from(String(value), 'base64').toString('latin1');
}

function encodeBase64(value) {
  const binary = String(value);
  for (let i = 0; i < binary.length; i++) {
    if (binary.charCodeAt(i) > 0xff) {
      throw new TypeError('The string to be encoded contains characters outside of the Latin1 range.');
    }
  }
  return Buffer.from(binary, 'latin1').toString('base64');
}

const CONTEXT_GLOBALS_SCRIPT = `(function (encodeUtf8, decodeUtf8, decodeBase64, encodeBase64) {
  class TextEncoder {
    constructor() {
      this._encoding = 'utf-8';
    }
    get encoding() {
      return this._encoding;
    }
    encode(input = '') {
      const bytes = encodeUtf8(input);
      const result = new Uint8Array(bytes.length);
      for (let i = 0; i < bytes.length; i++) {
        result[i] = bytes[i];
      }
      return result;
    }
    encodeInto(source, destination) {
      const text = String(source);
      let read = 0;
      let written = 0;
      while (read < text.length) {
        const codePoint = text.codePointAt(read);
        const width = codePoint > 0xffff ? 2 : 1;
        const bytes = encodeUtf8(text.substring(read, read + width));
        if (written + bytes.length > destination.length) {
          break;
        }
        for (let i = 0; i < bytes.length; i++) {
          destination[written++] = bytes[i];
        }
        read += width;
      }
      return { read: read, written: written };
    }
  }
  class TextDecoder {
    constructor(label = 'utf-8', options = {}) {
      const normalized = String(label).trim().toLowerCase();
      if (normalized !== 'utf-8' && normalized !== 'utf8') {
        throw new RangeError('Unsupported encoding: ' + label);
      }
      this._encoding = 'utf-8';
      this._fatal = Boolean(options && options.fatal);
      this._ignoreBOM = Boolean(options && options.ignoreBOM);
    }
    get encoding() {
      return this._encoding;
    }
    get fatal() {
      return this._fatal;
    }
    get ignoreBOM() {
      return this._ignoreBOM;
    }
    decode(input, options) {
      if (input === undefined) {
        return '';
      }
      let view;
      if (input instanceof ArrayBuffer) {
        view = new Uint8Array(input);
      } else if (ArrayBuffer.isView(input)) {
        view = new Uint8Array(input.buffer, input.byteOffset, input.byteLength);
      } else {
        throw new TypeError('The input argument must be a BufferSource');
      }
      const bytes = [];
      for (let i = 0; i < view.length; i++) {
        bytes.push(view[i]);
      }
      return decodeUtf8(bytes, this._fatal, this._ignoreBOM);
    }
  }
  globalThis.TextEncoder = TextEncoder;
  globalThis.TextDecoder = TextDecoder;
  globalThis.atob = (value) => decodeBase64(value);
  globalThis.btoa = (value) => encodeBase64(value);
})(__flociEncodeUtf8, __flociDecodeUtf8, __flociAtob, __flociBtoa);`;

function createFunctionContext() {
  const sandbox = {
    console: createConsole(),
    require: createRequire(),
    __flociEncodeUtf8: utf8Encode,
    __flociDecodeUtf8: utf8Decode,
    __flociAtob: decodeBase64,
    __flociBtoa: encodeBase64,
  };
  const context = vm.createContext(sandbox);
  vm.runInContext(CONTEXT_GLOBALS_SCRIPT, context);
  delete sandbox.__flociEncodeUtf8;
  delete sandbox.__flociDecodeUtf8;
  delete sandbox.__flociAtob;
  delete sandbox.__flociBtoa;
  return context;
}

function describeError(error) {
  if (error !== null && error !== undefined && typeof error === 'object') {
    return {
      message: error.message !== undefined ? String(error.message) : String(error),
      stack: error.stack !== undefined ? String(error.stack) : null,
    };
  }
  return { message: String(error), stack: null };
}

async function runWorker() {
  const { code, eventJson } = workerData;
  try {
    const context = createFunctionContext();
    const script = new vm.Script('"use strict";\n' + code
      + '\n;typeof handler === "function" ? handler : undefined;',
      { filename: 'function.js' });
    const handler = script.runInContext(context);
    if (typeof handler !== 'function') {
      throw new Error('The function code does not declare a handler function.');
    }
    const invoke = vm.runInContext(
      '(function (handler, eventJson) { return handler(JSON.parse(eventJson)); })', context);
    let result = invoke(handler, eventJson);
    if (result !== null && (typeof result === 'object' || typeof result === 'function')
      && typeof result.then === 'function') {
      result = await result;
    }
    const normalized = result === undefined ? null : result;
    const resultJson = JSON.stringify(normalized);
    if (typeof resultJson !== 'string') {
      throw new Error('The function result cannot be serialized as JSON.');
    }
    parentPort.postMessage({ ok: true, resultJson });
  } catch (error) {
    parentPort.postMessage({ ok: false, error: describeError(error) });
  }
}

function runInWorker(code, eventJson, timeoutMs) {
  return new Promise((resolve) => {
    const worker = new Worker(new URL(import.meta.url), { workerData: { code, eventJson } });
    let settled = false;
    const timer = setTimeout(() => {
      if (settled) {
        return;
      }
      settled = true;
      worker.terminate().catch(() => {}).finally(() => resolve({
        ok: false,
        error: { message: 'Script execution timed out after ' + timeoutMs + 'ms' },
      }));
    }, timeoutMs);
    const finish = (payload) => {
      if (settled) {
        return;
      }
      settled = true;
      clearTimeout(timer);
      resolve(payload);
    };
    worker.on('message', (message) => {
      if (settled) {
        return;
      }
      if (message && message.ok === true) {
        finish({ ok: true, resultJson: message.resultJson });
      } else {
        finish({ ok: false, error: message && message.error ? message.error : { message: 'The function returned no result.' } });
      }
      worker.terminate().catch(() => {});
    });
    worker.on('error', (error) => {
      finish({ ok: false, error: describeError(error) });
    });
    worker.on('exit', () => {
      if (!settled) {
        finish({ ok: false, error: { message: 'The function worker exited before returning a result.' } });
      }
    });
  });
}

function send(res, status, body) {
  const payload = JSON.stringify(body);
  res.writeHead(status, { 'content-type': 'application/json', 'content-length': Buffer.byteLength(payload) });
  res.end(payload);
}

const readBody = (req) => new Promise((resolve, reject) => {
  const chunks = [];
  let size = 0;
  req.on('data', (chunk) => {
    size += chunk.length;
    if (size > MAX_BODY_BYTES) {
      reject(Object.assign(new Error('request body exceeds ' + MAX_BODY_BYTES + ' bytes'), { status: 413 }));
      req.destroy();
      return;
    }
    chunks.push(chunk);
  });
  req.on('end', () => resolve(Buffer.concat(chunks).toString('utf8')));
  req.on('error', reject);
});

if (isMainThread) {
  http.createServer((req, res) => {
    if (req.method === 'GET' && req.url === '/health') {
      send(res, 200, { ok: true, runtime: process.version });
      return;
    }
    if (req.method !== 'POST' || req.url !== '/run') {
      send(res, 404, { ok: false, error: { message: 'Not found' } });
      return;
    }
    readBody(req).then(async (raw) => {
      let request;
      try {
        request = JSON.parse(raw);
      } catch (error) {
        send(res, 400, { ok: false, error: { message: 'The request is not JSON.' } });
        return;
      }
      const timeoutMs = Number(request.timeoutMs) > 0 ? Number(request.timeoutMs) : 1000;
      const result = await runInWorker(String(request.code || ''),
        JSON.stringify(request.event || {}), timeoutMs);
      if (result.ok) {
        const body = '{"ok":true,"result":' + result.resultJson + '}';
        res.writeHead(200, { 'content-type': 'application/json', 'content-length': Buffer.byteLength(body) });
        res.end(body);
        return;
      }
      send(res, 200, { ok: false, error: result.error });
    }).catch((error) => {
      if (!res.headersSent) {
        send(res, error && error.status === 413 ? 413 : 400,
          { ok: false, error: describeError(error) });
      }
    });
  }).listen(PORT, () => console.log('CloudFront Functions runtime listening on ' + PORT));
} else {
  await runWorker();
}
