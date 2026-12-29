// Runs Better Auth for many databases at once, each as an instance that its caller sets up.
//   GET  /health                  the sidecar contract
//   PUT  /instances/<id>          sets an instance up: {baseURL, secret, database, options}
//   POST /instances/<id>/verify   {token}: the {claims} of a user token, or {refused}
//   *    /instances/<id>/auth/... Better Auth's own routes
// A request that ran nothing, and may be sent again once the instance is set up, is answered with the header
// x-instance: "unknown" for one that is not set up, "no-database" for one whose database is not there.
import { execFile } from 'node:child_process';
import { createServer } from 'node:http';
import { promisify } from 'node:util';

const PACKAGES = ['better-auth@1.7.7', 'pg@8.23.1'];
/** What the packages depend on is installed as of this day, so it stays the same too. */
const PACKAGES_AS_OF = '2026-12-29T00:00:00Z';
const VERSION = PACKAGES[0].split('@')[1];
const BASE_PATH = '/auth';
const TOKEN_LIFETIME = '15m';
/** The origins and URLs of a request that its caller trusts beside those of the options, as a JSON array. */
const TRUSTED = 'x-trusted-origins';
const DRAIN_MILLIS = 60_000;
const ROUTE = /^\/instances\/([A-Za-z0-9-]+)(\/[^?]*)?(\?.*)?$/;

const instances = new Map();
let library;

/** The packages, installed by the first who needs them. One that fails is tried again by the next. */
function load() {
  library ??= install().catch((error) => {
    library = undefined;
    throw error;
  });
  return library;
}

async function install() {
  if (!process.env.AUTH_PACKAGES_INSTALLED) {
    await promisify(execFile)('npm',
      ['install', `--before=${PACKAGES_AS_OF}`, '--ignore-scripts', '--no-audit', '--no-fund',
        '--omit=peer', '--save-exact', ...PACKAGES]);
  }
  const [auth, migration, plugins, node, pg] = await Promise.all([import('better-auth'),
    import('better-auth/db/migration'), import('better-auth/plugins'), import('better-auth/node'), import('pg')]);
  return { ...auth, ...migration, jwt: plugins.jwt, toNodeHandler: node.toNodeHandler, Pool: pg.default.Pool };
}

function trustedOrigins(own, request) {
  const sent = request?.headers.get(TRUSTED);
  return sent ? [...own, ...JSON.parse(sent)] : own;
}

async function setUp({ baseURL, secret, database, options }) {
  const { betterAuth, getMigrations, jwt, toNodeHandler, Pool } = await load();
  const pool = new Pool({ ...database, connectionTimeoutMillis: 10_000 });
  // One that waits in the pool when its database stops. The next query meets the error itself.
  pool.on('error', () => {});
  const all = {
    ...options,
    baseURL,
    basePath: BASE_PATH,
    secret,
    database: pool,
    telemetry: { enabled: false },
    trustedOrigins: (request) => trustedOrigins(options.trustedOrigins ?? [], request),
    plugins: [jwt({
      jwt: {
        expirationTime: TOKEN_LIFETIME,
        definePayload: ({ user, session }) => ({
          email: user.email,
          email_verified: user.emailVerified,
          name: user.name,
          role: 'authenticated',
          aal: 'aal1',
          session_id: session.id,
        }),
      },
    })],
  };
  try {
    await (await getMigrations(all)).runMigrations();
    const auth = betterAuth(all);
    return { auth, pool, handle: toNodeHandler(auth) };
  } catch (error) {
    await pool.end();
    throw error;
  }
}

/** The claims of a token whose session has not ended. */
async function verify({ auth, pool }, { token }) {
  const { payload } = await auth.api.verifyJWT({ body: { token } });
  if (!payload) {
    return { refused: 'invalid' };
  }
  const { rows } = await pool.query('SELECT 1 FROM session WHERE id = $1 AND "expiresAt" > now()',
    [payload.session_id]);
  return rows.length ? { claims: payload } : { refused: 'ended' };
}

async function json(request) {
  const chunks = [];
  for await (const chunk of request) chunks.push(chunk);
  return JSON.parse(Buffer.concat(chunks).toString('utf8'));
}

function answer(response, status, body, headers = {}) {
  response.writeHead(status, { 'content-type': 'application/json', ...headers });
  response.end(JSON.stringify(body));
}

async function serve(request, response) {
  if (request.url === '/health') {
    return answer(response, 200, { status: 'ok', name: 'better-auth', version: VERSION, contract: '1' });
  }
  const [, id, path = '', query = ''] = ROUTE.exec(request.url) ?? [];
  if (!id) {
    return answer(response, 404, { code: 'NOT_FOUND' });
  }
  if (request.method === 'PUT' && !path) {
    const made = await setUp(await json(request));
    const before = instances.get(id);
    instances.set(id, made);
    // Requests that began before still use it.
    if (before) setTimeout(() => before.pool.end().catch(() => {}), DRAIN_MILLIS).unref();
    return answer(response, 200, {});
  }
  const instance = instances.get(id);
  if (!instance) {
    return answer(response, 404, { code: 'NOT_FOUND' }, { 'x-instance': 'unknown' });
  }
  // A database that is not there is found out before the request has done anything, so it can be sent again.
  try {
    await instance.pool.query('SELECT 1');
  } catch (error) {
    return answer(response, 503, { code: 'DATABASE_UNAVAILABLE', message: error.message },
      { 'x-instance': 'no-database' });
  }
  if (request.method === 'POST' && path === '/verify') {
    return answer(response, 200, await verify(instance, await json(request)));
  }
  request.url = path + query;
  return instance.handle(request, response);
}

createServer((request, response) => {
  serve(request, response).catch((error) => {
    console.error(error);
    if (response.headersSent) {
      response.destroy();
    } else {
      answer(response, 500, { code: 'INTERNAL_SERVER_ERROR',
        message: String(error?.stderr || error?.message || error) });
    }
  });
}).listen(Number(process.env.PORT ?? 3000));
// So that the first who asks waits less.
load().catch((error) => console.error(error));
