// Runs Better Auth for many databases at once, each as an instance that its caller sets up.
//   GET  /health                  the sidecar contract
//   PUT  /instances/<id>          sets an instance up: {baseURL, secret, database, options, plugins}
//   POST /instances/<id>/verify   {token}: the {claims} of a user token, or {refused}
//   *    /instances/<id>/auth/... Better Auth's own routes, and those of the client SDK's token mode
// It sends no email itself. The answer to a request that makes some has them in the header x-emails, as the base64 of
// [{flow, to, variables}].
// A request that ran nothing, and may be sent again once the instance is set up, is answered with the header
// x-instance: "unknown" for one that is not set up, "no-database" for one whose database is not there.
import { AsyncLocalStorage } from 'node:async_hooks';
import { execFile } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { createServer } from 'node:http';
import { promisify } from 'node:util';

// The core is named since npm takes a newer one for the passkeys otherwise, which does not go with the rest.
const PACKAGES = ['better-auth@1.7.7', '@better-auth/core@1.7.7', '@better-auth/passkey@1.7.7', 'pg@8.23.1'];
/** What the packages depend on is installed as of this day, so it stays the same too. */
const PACKAGES_AS_OF = '2026-12-29T00:00:00Z';
const VERSION = PACKAGES[0].split('@')[1];
const BASE_PATH = '/auth';
const TOKEN_LIFETIME = '15m';
/** The origins and URLs of a request that its caller trusts beside those of the options, as a JSON array. */
const TRUSTED = 'x-trusted-origins';
const DRAIN_MILLIS = 60_000;
/** How long after an email another to the same address is held back. The request is answered all the same. */
const EMAIL_WAIT_MILLIS = 60_000;
/** What a link opens when the app has named no page. */
const OPENED = `${BASE_PATH}/opened`;
/** The routes that an email links to. */
const LINKS = /^\/auth\/(verify-email|magic-link\/verify|reset-password\/[^/]+|delete-user\/callback)$/;
/** The errors of a link that open the backend's own page, and not the app's. */
const LINK_ERRORS = ['INVALID_TOKEN', 'TOKEN_EXPIRED'];
const CODE_LIFETIME_MILLIS = 120_000;
/** The routes that start a sign-in with a provider, or the linking of one. */
const PROVIDER_STARTS = [`${BASE_PATH}/sign-in/social`, `${BASE_PATH}/link-social`];
/** The route a provider sends the browser back to. The library turns a form that comes there into a GET. */
const CALLBACK = /^\/auth\/callback\/[^/]+$/;
/** How long the library waits for a provider to send the browser back. */
const FLOW_LIFETIME_MILLIS = 600_000;
/** The routes of a first step that comes by email, whose second one must not come from the same mailbox. */
const EMAILED_CODE = `${BASE_PATH}/sign-in/email-otp`;
const EMAILED_LINK = `${BASE_PATH}/magic-link/verify`;
const isEmailed = (path) => [EMAILED_CODE, EMAILED_LINK].includes(path);
/** How long the library waits for the second step. */
const STEP_LIFETIME_MILLIS = 600_000;
/** The wrong codes that lock a user whose only second step is the emailed code, and the time they are counted in. */
const MAX_WRONG_CODES = 10;
const WRONG_CODES_MILLIS = 900_000;
const ADMIN = `${BASE_PATH}/admin/`;
/** Set by Floci on a request that was signed with AWS credentials, which acts for no user. */
const SIGNED = 'x-signed';
/** Floci's, on each request. A server that was started without one takes any. */
const KEY = 'x-floci-key';
const MAX_PAGE = 1000;
const MAX_OFFSET = 1_000_000;
/** The routes that create or use a passkey. */
const PASSKEY_USE = /^\/auth\/passkey\/(generate|verify)-/;
const ROUTE = /^\/instances\/([A-Za-z0-9-]+)(\/[^?]*)?(\?.*)?$/;

const instances = new Map();
/** The request that is being answered: {path, origin, trusted, emails}. */
const current = new AsyncLocalStorage();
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
  const [auth, migration, plugins, node, api, passkeys, core, pg] = await Promise.all([import('better-auth'),
    import('better-auth/db/migration'), import('better-auth/plugins'), import('better-auth/node'),
    import('better-auth/api'), import('@better-auth/passkey'),
    import('@better-auth/core/context'), import('pg')]);
  return { ...auth, ...migration, jwt: plugins.jwt, emailOTP: plugins.emailOTP,
    magicLink: plugins.magicLink, genericOAuth: plugins.genericOAuth, admin: plugins.admin,
    twoFactor: plugins.twoFactor, passkey: passkeys.passkey, APIError: api.APIError,
    toNodeHandler: node.toNodeHandler, runWithTransaction: core.runWithTransaction, Pool: pg.default.Pool };
}

function trustedOrigins(own, request) {
  const sent = request?.headers.get(TRUSTED);
  return sent ? [...own, ...JSON.parse(sent)] : own;
}

/** Whether an entry of the trusted origins is that of a URL, and not a pattern that it fits. */
function trustsExactly(own, url) {
  const sent = current.getStore().trusted;
  return [...own, ...sent].some((entry) => !entry.includes('*')
    && (/^https?:/.test(url) ? URL.canParse(url) && new URL(url).origin === entry : url.startsWith(entry)));
}

/** The callbacks that make the emails of an instance. */
function emails(options) {
  const sentAt = new Map();
  const add = (flow, to, variables) => current.getStore().emails.push({ flow, to, variables });
  const addOnce = (kind, flow, to, variables) => {
    const key = `${kind}:${to.toLowerCase()}`;
    if (sentAt.get(key) > Date.now()) return;
    sentAt.set(key, Date.now() + EMAIL_WAIT_MILLIS);
    setTimeout(() => sentAt.delete(key), EMAIL_WAIT_MILLIS).unref();
    add(flow, to, variables);
  };
  // The library names the root for no page, which is not the app's but the backend's.
  const link = (url) => {
    const linked = new URL(url);
    if (['', '/'].includes(linked.searchParams.get('callbackURL') ?? '')) {
      const { path, origin } = current.getStore();
      linked.searchParams.set('callbackURL', path === `${BASE_PATH}/sign-in/email` && origin
        && trustsExactly(options.trustedOrigins ?? [], origin) ? `${origin}/` : OPENED);
    }
    return linked.href;
  };
  return {
    async verification({ user, url }) {
      const variables = { confirmationUrl: link(url) };
      if (current.getStore().path === `${BASE_PATH}/sign-up/email`) {
        add('verification', user.email, variables);
      } else {
        addOnce('verification', 'verification', user.email, variables);
      }
    },
    async resetPassword({ user, url }) {
      addOnce('resetPassword', 'resetPassword', user.email, { resetUrl: link(url) });
    },
    async changeEmail({ user, newEmail, url }) {
      addOnce('verification', 'changeEmail', user.email, { confirmationUrl: link(url), newEmail });
    },
    async deleteUser({ user, url }) {
      add('deleteUser', user.email, { confirmationUrl: link(url) });
    },
    async magicLink({ email, url }, disableSignUp, context) {
      // The library sends one that it refuses once it is opened.
      if (!disableSignUp || await context.context.internalAdapter.findUserByEmail(email)) {
        add('magicLink', email, { magicLinkUrl: link(url) });
      }
    },
    async emailOtp({ email, otp }) {
      add('emailOtp', email, { otp });
    },
  };
}

/** The second step, after an emailed link or code too. The library asks for it after a password only. */
function secondStep({ twoFactor }, { otp }, send) {
  const plugin = twoFactor(otp?.enabled ? { otpOptions: { sendOTP: ({ user, otp: code }) =>
    send.emailOtp({ email: user.email, otp: code }) } } : {});
  const [hook] = plugin.hooks.after;
  const matches = hook.matcher;
  hook.matcher = (context) => matches(context)
    || isEmailed(`${BASE_PATH}${context.path}`);
  return plugin;
}

/**
 * What the first sign-in by email of a user with an unproven address removes. The library removes the password, the
 * linked accounts and the sessions itself, but not what its plugins keep.
 */
function untilProven(plugins) {
  const proves = (data, context) => data?.emailVerified === true
    && isEmailed(`${BASE_PATH}${context?.path}`);
  return { user: { update: {
    before: async (data, context) => (plugins.twoFactor && proves(data, context)
      ? { data: { twoFactorEnabled: false } } : undefined),
    after: async (user, context) => {
      if (proves(user, context)) {
        const { adapter } = context.context;
        for (const model of ['twoFactor', 'passkey'].filter((each) => plugins[each])) {
          await adapter.deleteMany({ model, where: [{ field: 'userId', value: user.id }] });
        }
      }
    },
  } } };
}

/** Passkeys, each used with the PIN, fingerprint or face of the user. */
function passkeys({ passkey, APIError }, { rpId, origins, appName }) {
  const check = (info) => {
    if (!info.userVerified) {
      throw new APIError('BAD_REQUEST', { code: 'PASSKEY_USER_VERIFICATION_REQUIRED',
        message: 'The device did not check who is using the passkey. Sign in another way.' });
    }
  };
  return passkey({ rpID: rpId, rpName: appName, ...(origins ? { origin: origins } : {}),
    registration: { afterVerification: async ({ verification }) => check(verification.registrationInfo) },
    authentication: { afterVerification: async ({ verification }) => check(verification.authenticationInfo) } });
}

async function setUp({ baseURL, secret, database, options, plugins = {} }) {
  const loaded = await load();
  const { betterAuth, getMigrations, jwt, admin, emailOTP, magicLink, genericOAuth, toNodeHandler, Pool } = loaded;
  const send = emails(options);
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
    emailAndPassword: { ...options.emailAndPassword, sendResetPassword: send.resetPassword },
    emailVerification: { ...options.emailVerification, sendVerificationEmail: send.verification },
    user: {
      changeEmail: { ...options.user?.changeEmail, sendChangeEmailConfirmation: send.changeEmail },
      deleteUser: { ...options.user?.deleteUser, sendDeleteAccountVerification: send.deleteUser },
    },
    databaseHooks: untilProven(plugins),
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
    }),
    admin(),
    ...(plugins.magicLink ? [magicLink({ ...plugins.magicLink,
      sendMagicLink: (sent, context) => send.magicLink(sent, plugins.magicLink.disableSignUp, context) })] : []),
    ...(plugins.emailOtp ? [emailOTP({ ...plugins.emailOtp, sendVerificationOTP: send.emailOtp })] : []),
    ...(plugins.genericOAuth ? [genericOAuth(plugins.genericOAuth)] : []),
    ...(plugins.twoFactor ? [secondStep(loaded, plugins.twoFactor, send)] : []),
    ...(plugins.passkey ? [passkeys(loaded, { ...plugins.passkey, appName: options.appName })] : [])],
  };
  try {
    await (await getMigrations(all)).runMigrations();
    const auth = betterAuth(all);
    const own = { pool, runWithTransaction: loaded.runWithTransaction, passwords: options.emailAndPassword ?? {},
      base: new URL(baseURL).origin, origins: options.trustedOrigins ?? [],
      passkeyHost: plugins.passkey && !plugins.passkey.origins ? plugins.passkey.rpId : null };
    return { auth, pool, handle: toNodeHandler((request) => handle(auth, own, request)) };
  } catch (error) {
    await pool.end();
    throw error;
  }
}

/** Answers a request with Better Auth, with what the client SDK and the emails need around it. */
function handle(auth, own, request) {
  const url = new URL(request.url);
  const store = { path: url.pathname, origin: request.headers.get('origin'),
    trusted: JSON.parse(request.headers.get(TRUSTED) ?? '[]'), emails: [] };
  return current.run(store, async () => {
    const answered = await route(auth, own, request, url);
    if (!store.emails.length) {
      return answered;
    }
    const response = new Response(answered.body, answered);
    response.headers.set('x-emails', Buffer.from(JSON.stringify(store.emails)).toString('base64'));
    return response;
  });
}

async function route(auth, settings, request, url) {
  const { origins: own, passkeyHost } = settings;
  if (request.method === 'GET' && url.pathname === OPENED) {
    return new Response('<!DOCTYPE html><html lang="en"><title>Link opened</title>'
      + '<p>The link worked. You can close this page.</p></html>', { headers: { 'content-type': 'text/html' } });
  }
  if (url.pathname.startsWith(ADMIN)) {
    return (request.headers.has(SIGNED) ? administer : asAdmin)(auth, settings, request, url);
  }
  if (request.method === 'POST' && url.pathname === `${BASE_PATH}/revoke-session`) {
    return revokeOwn(auth, request);
  }
  if (request.method === 'GET' && url.pathname === `${BASE_PATH}/ui/return`) {
    return leavePage(auth, settings, request, url);
  }
  if (request.method === 'POST' && url.pathname === `${BASE_PATH}/token-mode/exchange`) {
    return exchange(auth, await request.json().catch(() => null) ?? {});
  }
  if (request.method === 'POST' && url.pathname === `${BASE_PATH}/token-mode/resume`) {
    return resume(auth, request, await request.json().catch(() => null) ?? {});
  }
  if (request.method === 'GET' && CALLBACK.test(url.pathname)) {
    return await park(auth, url) ?? auth.handler(request);
  }
  if (passkeyHost && PASSKEY_USE.test(url.pathname) && isOtherHost(request.headers.get('origin'), passkeyHost)) {
    return Response.json({ code: 'PASSKEY_ORIGIN_MISMATCH',
      message: `Passkeys work on ${passkeyHost} only. Set rpId and origins in plugins.passkey.` }, { status: 403 });
  }
  if (request.method === 'POST' && /^\/auth\/two-factor\/(send|verify)-otp$/.test(url.pathname)) {
    return emailedStep(auth, request, url);
  }
  let parks = null;
  if (request.method === 'POST') {
    const { callbackURL, amplifygen3Resume } = await request.clone().json().catch(() => ({})) ?? {};
    if (isTokenMode(callbackURL) && !trustsExactly(own, callbackURL)) {
      return Response.json({ code: 'TOKEN_MODE_CALLBACK_REQUIRED',
        message: 'In token mode the callbackURL has to be on an origin that is trusted exactly.' }, { status: 400 });
    }
    if (PROVIDER_STARTS.includes(url.pathname) && isTokenMode(callbackURL)) {
      if (amplifygen3Resume !== true) {
        return Response.json({ code: 'TOKEN_MODE_RESUME_REQUIRED',
          message: 'This client is too old to sign in with a provider in token mode.' }, { status: 400 });
      }
      parks = callbackURL;
    }
  }
  if (request.method === 'POST' && url.pathname === `${BASE_PATH}/change-email`) {
    const session = await auth.api.getSession({ headers: request.headers });
    if (session && !session.user.emailVerified) {
      return Response.json({ code: 'EMAIL_NOT_VERIFIED', message: 'Email not verified' }, { status: 403 });
    }
  }
  const response = await auth.handler(request);
  if (parks) {
    await expectCallback(auth, response, parks);
    return response;
  }
  // The library keeps the redirect of a link as the status, with the second step as the body.
  if (response.status < 400 && isEmailed(url.pathname)) {
    const body = await response.clone().json().catch(() => null);
    if (body?.twoFactorRedirect) {
      return afterEmail(auth, url, response, body.twoFactorMethods.filter((method) => method !== 'otp'));
    }
  }
  const location = response.headers.get('location');
  if (request.method !== 'GET' || !location || !LINKS.test(url.pathname)) {
    return response;
  }
  const target = new URL(location, url);
  if (LINK_ERRORS.includes(target.searchParams.get('error'))) {
    return new Response(null, { status: 302,
      headers: { location: `${BASE_PATH}/error?error=${target.searchParams.get('error')}` } });
  }
  return isTokenMode(target.href) ? land(auth, own, response, target) : response;
}

function isOtherHost(origin, host) {
  return Boolean(origin) && URL.canParse(origin) && new URL(origin).hostname !== host;
}

/** What identifies the second step that `cookies`, of a request or an answer, belong to, or null. */
async function stepOf(auth, cookies) {
  const { name } = (await auth.$context).createAuthCookie('two_factor');
  const cookie = cookies.map((each) => each.trim()).find((each) => each.startsWith(`${name}=`));
  return cookie ? decodeURIComponent(cookie.slice(name.length + 1).split(';')[0]).split('.')[0] : null;
}

/** The second step after a link or a code that came by email, with the methods that do not. */
async function afterEmail(auth, url, response, methods) {
  const refused = () => Response.json({ code: 'TWO_FACTOR_REQUIRES_PASSWORD',
    message: 'This account uses two-step verification. Sign in with your password.' }, { status: 403 });
  const cookies = response.headers.getSetCookie();
  let answered;
  if (url.pathname === EMAILED_CODE) {
    if (!methods.length) {
      return refused();
    }
    answered = Response.json({ twoFactorRedirect: true, twoFactorMethods: methods });
  } else {
    // The library has checked that the page is trusted before it sent the link.
    const page = decodeURIComponent(url.searchParams.get('callbackURL') ?? '');
    if (!page || page === OPENED || !URL.canParse(page, url)) {
      return refused();
    }
    const target = new URL(page, url);
    target.searchParams.set('error', 'TWO_FACTOR_REQUIRED');
    target.searchParams.set('two_factor_methods', methods.join(','));
    if (isTokenMode(target.href)) {
      toRoot(target);
    }
    answered = new Response(null, { status: 302, headers: { location: target.href } });
    if (!methods.length || isTokenMode(target.href)) {
      return answered;
    }
  }
  await keep(auth, 'emailed', await stepOf(auth, cookies), true, STEP_LIFETIME_MILLIS);
  cookies.forEach((cookie) => answered.headers.append('set-cookie', cookie));
  return answered;
}

/** Sends or checks an emailed code as the second step, or for a signed-in user who turns it on. */
async function emailedStep(auth, request, url) {
  const step = await stepOf(auth, (request.headers.get('cookie') ?? '').split(';'));
  if (!step || await auth.api.getSession({ headers: request.headers })) {
    return auth.handler(request);
  }
  const { internalAdapter, adapter } = await auth.$context;
  if (await internalAdapter.findVerificationValue(identifier('emailed', step))) {
    return Response.json({ code: 'EMAILED_SECOND_FACTOR_REFUSED',
      message: 'The first step came by email. Use an authenticator app or a backup code.' }, { status: 403 });
  }
  const user = (await internalAdapter.findVerificationValue(step))?.value;
  // The library counts for a user with an authenticator app.
  if (!user || url.pathname.endsWith('/send-otp')
    || await adapter.findOne({ model: 'twoFactor', where: [{ field: 'userId', value: user }] })) {
    return auth.handler(request);
  }
  return withinLimit(auth, user, () => auth.handler(request));
}

/** The answer to a code that `check` gives, unless the user has sent too many wrong ones. They outlast a restart. */
async function withinLimit(auth, user, check) {
  const { adapter } = await auth.$context;
  const model = 'verification';
  const now = new Date();
  const ofUser = { field: 'identifier', value: `wrong-code:${user}` };
  // Counted before it is checked, so that many at once do not get past the limit.
  const { id } = await adapter.create({ model, data: { identifier: ofUser.value, value: '', createdAt: now,
    updatedAt: now, expiresAt: new Date(now.getTime() + WRONG_CODES_MILLIS) } });
  const forget = () => adapter.deleteMany({ model, where: [{ field: 'id', value: id }] });
  const others = (await adapter.findMany({ model, where: [ofUser] }))
    .filter((each) => each.id !== id && new Date(each.expiresAt) > now);
  if (others.length >= MAX_WRONG_CODES) {
    await forget();
    const seconds = (Math.min(...others.map((each) => new Date(each.expiresAt).getTime())) - now) / 1000;
    return Response.json({ code: 'ACCOUNT_TEMPORARILY_LOCKED', message: 'Too many wrong codes. Try again later.' },
      { status: 429, headers: { 'retry-after': `${Math.ceil(seconds)}` } });
  }
  const response = await check();
  if (response.ok) {
    await adapter.deleteMany({ model, where: [ofUser] });
  } else if (response.status !== 401) {
    await forget();
  }
  return response;
}

function isTokenMode(url) {
  return typeof url === 'string' && URL.canParse(url) && new URL(url).searchParams.get('amplifygen3_mode') === 'token';
}

/** Keeps `value` under a secret, of which only the hash is stored, until it is taken or its time is over. */
async function keep(auth, kind, secret, value, millis) {
  await (await auth.$context).internalAdapter.createVerificationValue({ identifier: identifier(kind, secret),
    value: JSON.stringify(value), expiresAt: new Date(Date.now() + millis) });
}

/** What is kept under a secret, once, or null. */
async function take(auth, kind, secret) {
  const kept = typeof secret === 'string' && secret
    ? await (await auth.$context).internalAdapter.consumeVerificationValue(identifier(kind, secret)) : null;
  return kept && new Date(kept.expiresAt) >= new Date() ? JSON.parse(kept.value) : null;
}

const identifier = (kind, secret) => `token-mode-${kind}:${createHash('sha256').update(secret).digest('hex')}`;

/** A request that is refused, as the library answers one. */
class Refusal extends Error {
  constructor(status, code, message) {
    super(message);
    this.status = status;
    this.code = code;
  }
}

const badRequest = (message) => new Refusal(400, 'VALIDATION_ERROR', message);
const noUser = () => new Refusal(404, 'USER_NOT_FOUND', 'User not found');
const taken = () => new Refusal(400, 'USER_ALREADY_EXISTS_USE_ANOTHER_EMAIL',
  'User already exists. Use another email.');
const noSession = () => new Refusal(404, 'SESSION_NOT_FOUND', 'Session not found');

function whole(params, name, max, usual) {
  const sent = params.get(name);
  if (sent !== null && (!/^\d{1,9}$/.test(sent) || Number(sent) > max)) {
    throw badRequest(`${name} has to be a whole number from 0 to ${max}`);
  }
  return sent === null ? usual : Number(sent);
}

function oneOf(params, name, values, usual) {
  const value = params.get(name) ?? usual;
  if (value !== undefined && !values.includes(value)) {
    throw badRequest(`${name} has to be one of ${values.join(', ')}`);
  }
  return value;
}

function words(body, name, max = Infinity) {
  const value = body[name];
  if (typeof value !== 'string' || !value || value.length > max) {
    throw badRequest(`${name} has to be a string${max === Infinity ? '' : ` of up to ${max} characters`}`);
  }
  return value;
}

/** What an admin sets of a user, with an email in the form it is stored in. */
function userData(data, names) {
  if (typeof data !== 'object' || data === null || Array.isArray(data) || !Object.keys(data).length) {
    throw badRequest('data has to be an object with what to set');
  }
  const unknown = Object.keys(data).find((name) => !names.includes(name));
  if (unknown) {
    throw badRequest(['banned', 'banReason', 'banExpires'].includes(unknown)
      ? `${unknown} cannot be set here. Use ban-user and unban-user` : `${unknown} cannot be set`);
  }
  for (const [name, value] of Object.entries(data)) {
    if (name === 'emailVerified' ? typeof value !== 'boolean'
      : typeof value !== 'string' && !(name === 'image' && value === null)) {
      throw badRequest(`${name} is of the wrong type`);
    }
  }
  return data.email === undefined ? data : { ...data, email: address(data.email) };
}

function address(email) {
  if (!/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email)) {
    throw new Refusal(400, 'INVALID_EMAIL', 'Invalid email');
  }
  return email.toLowerCase();
}

function password(value, { minPasswordLength = 8, maxPasswordLength = 128 }) {
  if (typeof value !== 'string' || value.length < minPasswordLength) {
    throw new Refusal(400, 'PASSWORD_TOO_SHORT', 'Password too short');
  }
  if (value.length > maxPasswordLength) {
    throw new Refusal(400, 'PASSWORD_TOO_LONG', 'Password too long');
  }
  return value;
}

async function unused(internalAdapter, email, id) {
  const known = await internalAdapter.findUserByEmail(email);
  if (known && known.user.id !== id) {
    throw taken();
  }
  return known;
}

/** Ends the sessions of a user, and those the user started as another one. */
async function signOut({ internalAdapter, adapter }, userId) {
  await internalAdapter.deleteUserSessions(userId);
  await adapter.deleteMany({ model: 'session', where: [{ field: 'impersonatedBy', value: userId }] });
}

async function inTransaction(pool, end, work) {
  const client = await pool.connect();
  try {
    await client.query('BEGIN');
    const result = await work(client);
    await client.query(end);
    return result;
  } catch (error) {
    await client.query('ROLLBACK').catch(() => {});
    throw error;
  } finally {
    client.release();
  }
}

/** One statement, so that a user who cannot go keeps the sessions and accounts too. */
async function removeUser(database, id) {
  try {
    const { rowCount } = await database.query('DELETE FROM "user" WHERE id = $1', [id]);
    if (!rowCount) {
      throw noUser();
    }
  } catch (error) {
    if (error.code === '23503') {
      throw new Refusal(409, 'USER_HAS_DEPENDENT_ROWS',
        `The user still has rows in ${error.schema}.${error.table}. Delete or reassign them first.`);
    }
    throw error;
  }
}

/** What an admin can do for a request that AWS credentials signed, by the paths of the client SDK. */
const ADMIN_ROUTES = {
  'POST create-user': async ({ body, internalAdapter, context, passwords, runWithTransaction }) => {
    const { data = {}, role } = body;
    const extra = Object.keys(data ?? {}).length ? userData(data, ['emailVerified', 'image', 'role']) : {};
    const email = address(words(body, 'email'));
    const name = words(body, 'name');
    const secret = body.password === undefined ? null : password(body.password, passwords);
    if (role !== undefined) {
      words(body, 'role');
    }
    await unused(internalAdapter, email);
    const hash = secret && await context.password.hash(secret);
    return runWithTransaction(context.adapter, async () => {
      const user = await internalAdapter.createUser({ emailVerified: false, ...extra, email, name,
        role: role ?? extra.role ?? 'user' }, { method: 'admin' });
      if (hash) {
        await internalAdapter.linkAccount({ providerId: 'credential', accountId: user.id, userId: user.id,
          password: hash });
      }
      return { user };
    });
  },
  'GET list-users': async ({ params, pool }) => {
    const limit = whole(params, 'limit', MAX_PAGE, 100);
    const offset = whole(params, 'offset', MAX_OFFSET, 0);
    const field = oneOf(params, 'searchField', ['email', 'name'], 'email');
    const operator = oneOf(params, 'searchOperator', ['contains', 'starts_with'], 'contains');
    const sortBy = oneOf(params, 'sortBy', ['createdAt', 'email', 'name']);
    const direction = oneOf(params, 'sortDirection', ['asc', 'desc'], 'asc');
    const value = params.get('searchValue') ?? '';
    if (value.length > 256) {
      throw badRequest('searchValue has to be a string of up to 256 characters');
    }
    const at = `strpos(lower("${field}"), lower($1))`;
    const where = `WHERE $1 = '' OR ${at} ${operator === 'contains' ? '> 0' : '= 1'}`;
    const { rows: [{ total }] } = await pool.query(`SELECT count(*)::int AS total FROM "user" ${where}`, [value]);
    const { rows: users } = await pool.query(`SELECT id, name, email, "emailVerified", image, "createdAt", "updatedAt",
      role, banned, "banReason", "banExpires" FROM "user" ${where}
      ORDER BY ${sortBy ? `"${sortBy}" ${direction}, ` : ''}id LIMIT $2 OFFSET $3`, [value, limit, offset]);
    return { users, total, limit, offset };
  },
  'GET get-user': async ({ params, internalAdapter }) => {
    const user = await internalAdapter.findUserById(params.get('id') ?? '');
    if (!user) {
      throw noUser();
    }
    return { user };
  },
  'POST update-user': async ({ body, internalAdapter }) => {
    const data = userData(body.data, ['name', 'image', 'email', 'emailVerified', 'role']);
    const user = await internalAdapter.findUserById(words(body, 'userId'));
    if (!user) {
      throw noUser();
    }
    const moves = data.email !== undefined && data.email !== user.email;
    if (moves) {
      await unused(internalAdapter, data.email, user.id);
    }
    return { user: await internalAdapter.updateUser(user.id, { ...(moves ? { emailVerified: false } : {}), ...data }) };
  },
  'POST remove-user': async ({ body, pool, context }) => {
    const id = words(body, 'userId');
    await removeUser(pool, id);
    await signOut(context, id);
    return { success: true };
  },
  'POST set-user-password': async ({ body, pool, context, passwords }) => {
    const userId = words(body, 'userId');
    const hash = await context.password.hash(password(body.newPassword, passwords));
    await inTransaction(pool, 'COMMIT', async (client) => {
      // Holds the user, so that two of these at once do not both add a password.
      const { rowCount: known } = await client.query('SELECT 1 FROM "user" WHERE id = $1 FOR UPDATE', [userId]);
      if (!known) {
        throw noUser();
      }
      const { rowCount: changed } = await client.query(`UPDATE account SET password = $2, "updatedAt" = now()
        WHERE "userId" = $1 AND "providerId" = 'credential'`, [userId, hash]);
      if (!changed) {
        await client.query(`INSERT INTO account (id, "accountId", "providerId", "userId", password, "createdAt",
          "updatedAt") VALUES ($3, $1, 'credential', $1, $2, now(), now())`,
          [userId, hash, context.generateId({ model: 'account' })]);
      }
    });
    return { status: true };
  },
  'GET list-sessions': ({ params, pool }) => sessions(pool, params),
  'GET list-user-sessions': ({ params, pool }) => {
    if (!params.get('userId')) {
      throw badRequest('userId is missing');
    }
    return sessions(pool, params, params.get('userId'));
  },
  'POST revoke-user-sessions': async ({ body, context }) => {
    await signOut(context, words(body, 'userId'));
    return { success: true };
  },
  'POST revoke-session': async ({ body, context }) => {
    const session = await sessionOf(context.adapter, words(body, 'token'));
    if (!session) {
      throw noSession();
    }
    await context.internalAdapter.deleteSession(session.token);
    return { success: true };
  },
  'POST ban-user': async ({ body, context, internalAdapter }) => {
    const userId = words(body, 'userId');
    const banReason = body.banReason === undefined ? null : words(body, 'banReason', 1024);
    if (!await internalAdapter.findUserById(userId)) {
      throw noUser();
    }
    const user = await internalAdapter.updateUser(userId, { banned: true, banReason, banExpires: null });
    await signOut(context, userId);
    return { user };
  },
  'POST unban-user': async ({ body, internalAdapter }) => {
    const userId = words(body, 'userId');
    if (!await internalAdapter.findUserById(userId)) {
      throw noUser();
    }
    return { user: await internalAdapter.updateUser(userId, { banned: false, banReason: null, banExpires: null }) };
  },
};

async function sessions(pool, params, userId = null) {
  const limit = whole(params, 'limit', MAX_PAGE, 100);
  const offset = whole(params, 'offset', MAX_OFFSET, 0);
  const where = 'WHERE $1::text IS NULL OR "userId" = $1';
  const { rows: [{ total }] } = await pool.query(`SELECT count(*)::int AS total FROM session ${where}`, [userId]);
  const { rows } = await pool.query(`SELECT id, token, "userId", "expiresAt", "createdAt", "updatedAt", "ipAddress",
    "userAgent", "impersonatedBy" FROM session ${where} ORDER BY id LIMIT $2 OFFSET $3`, [userId, limit, offset]);
  return { sessions: rows, total };
}

/** The session with a token or an ID. */
async function sessionOf(adapter, value) {
  return await adapter.findOne({ model: 'session', where: [{ field: 'token', value }] })
    ?? adapter.findOne({ model: 'session', where: [{ field: 'id', value }] });
}

function refused(error) {
  if (error.code === '23505' && error.table === 'user') {
    return refused(taken());
  }
  if (error instanceof Refusal) {
    return Response.json({ code: error.code, message: error.message }, { status: error.status });
  }
  throw error;
}

async function administer(auth, { pool, passwords, runWithTransaction }, request, url) {
  const route = ADMIN_ROUTES[`${request.method} ${url.pathname.slice(ADMIN.length)}`];
  if (!route) {
    return Response.json({ code: 'NOT_FOUND', message: 'Not found' }, { status: 404 });
  }
  const context = await auth.$context;
  try {
    const body = request.method === 'POST' ? await request.json().catch(() => null) ?? {} : {};
    return Response.json(await route({ params: url.searchParams, body, pool, passwords, context,
      runWithTransaction, internalAdapter: context.internalAdapter }));
  } catch (error) {
    return refused(error);
  }
}

async function mayRemove(auth, { headers }) {
  const { success } = await auth.api.userHasPermission({ headers, body: { permissions: { user: ['delete'] } } })
    .catch(() => ({}));
  return success === true;
}

/** A signed-in user with the role of an admin asks the library itself. */
async function asAdmin(auth, { pool }, request, url) {
  const { userId } = await request.clone().json().catch(() => ({})) ?? {};
  if (url.pathname === `${ADMIN}remove-user` && typeof userId === 'string' && await mayRemove(auth, request)) {
    try {
      // The library removes the sessions and accounts first, and would leave a user who has to stay without them.
      await inTransaction(pool, 'ROLLBACK', (client) => removeUser(client, userId));
    } catch (error) {
      return refused(error);
    }
  }
  const response = await auth.handler(request);
  if (response.ok && userId && ['ban-user', 'remove-user', 'revoke-user-sessions']
    .includes(url.pathname.slice(ADMIN.length))) {
    await signOut(await auth.$context, userId);
  }
  return response;
}

/** The library takes the token of a session only, and says that it ended one when there was none. */
async function revokeOwn(auth, request) {
  const body = await request.clone().json().catch(() => null) ?? {};
  const current = await auth.api.getSession({ headers: request.headers });
  if (!current || typeof body.token !== 'string') {
    return auth.handler(request);
  }
  const session = await sessionOf((await auth.$context).adapter, body.token);
  if (session?.userId !== current.user.id) {
    const { status, code, message } = noSession();
    return Response.json({ code, message }, { status });
  }
  return auth.handler(new Request(request, { body: JSON.stringify({ token: session.token }) }));
}

/** Sends the browser from the managed page back to the app, whose address Floci has checked. */
async function leavePage(auth, { origins: own, base }, request, url) {
  const app = Buffer.from(url.searchParams.get('to') ?? '', 'base64url').toString('utf8');
  const signIn = (error) => {
    const back = new URLSearchParams(url.search);
    if (error) {
      back.set('error', error);
    }
    return new Response(null, { status: 302, headers: { location: `${BASE_PATH}/ui/sign-in?${back}` } });
  };
  const session = url.searchParams.has('error') ? null : await auth.api.getSession({ headers: request.headers });
  if (!session) {
    return signIn();
  }
  if (!isTokenMode(app)) {
    return new Response(null, { status: 302, headers: { location: app } });
  }
  if (!trustsExactly(own, app) && new URL(app).origin !== base) {
    return signIn('INVALID_REDIRECT_URI');
  }
  // What binds the code to the client that asked. The client SDK always sends one.
  const challenge = new URL(app).searchParams.get('amplifygen3_challenge');
  if (!challenge) {
    return signIn('TOKEN_MODE_CHALLENGE_REQUIRED');
  }
  // The app gets the session, and this host, where the next user may sign in, keeps none of it.
  const { name, attributes } = (await auth.$context).createAuthCookie('session_token');
  const value = request.headers.get('cookie').split(';').map((each) => each.trim())
    .find((each) => each.startsWith(`${name}=`)).slice(name.length + 1);
  const lifetime = Math.floor((new Date(session.session.expiresAt) - Date.now()) / 1000);
  const line = (kept, age) => [`${name}=${kept}`, `Max-Age=${age}`, `Path=${attributes.path}`, 'HttpOnly',
    `SameSite=${attributes.sameSite}`, ...(attributes.domain ? [`Domain=${attributes.domain}`] : []),
    ...(attributes.secure ? ['Secure'] : []), ...(attributes.partitioned ? ['Partitioned'] : [])].join('; ');
  const target = new URL(app);
  toRoot(target);
  const code = randomBytes(32).toString('base64url');
  await keep(auth, 'code', code, { cookies: [line(value, lifetime)], challenge }, CODE_LIFETIME_MILLIS);
  target.searchParams.set('amplifygen3_code', code);
  return new Response(null, { status: 302, headers: { location: target.href, 'set-cookie': line('', 0) } });
}

/** The answer to a link of a client in token mode: it gets a code for the cookies, on the root page of its app. */
async function land(auth, own, response, target) {
  toRoot(target);
  const cookies = response.headers.getSetCookie();
  if (cookies.length && trustsExactly(own, target.href)) {
    const code = randomBytes(32).toString('base64url');
    await keep(auth, 'code', code, { cookies }, CODE_LIFETIME_MILLIS);
    target.searchParams.set('amplifygen3_code', code);
  }
  return new Response(null, { status: 302, headers: { location: target.href } });
}

/** Has `target` lead to the root page of its app, and name no page of another site to go on to. */
function toRoot(target) {
  const back = target.searchParams.get('amplifygen3_return');
  if (back !== null && !isPath(Buffer.from(back, 'base64url').toString('utf8'), target)) {
    target.searchParams.delete('amplifygen3_return');
  }
  if (/^https?:$/.test(target.protocol)) {
    target.pathname = '/';
  }
}

/** Remembers that the client that started a flow in token mode is the one to finish it. */
async function expectCallback(auth, response, callbackURL) {
  const { url } = response.ok ? await response.clone().json().catch(() => ({})) ?? {} : {};
  const state = url && URL.canParse(url) ? new URL(url).searchParams.get('state') : null;
  if (state) {
    await keep(auth, 'flow', state, callbackURL, FLOW_LIFETIME_MILLIS);
  }
}

/**
 * Leaves what a provider sent back to the client that started the flow, since the browser has no cookie of it here.
 * Gives null for a flow that is not in token mode.
 */
async function park(auth, url) {
  const callbackURL = await take(auth, 'flow', url.searchParams.get('state'));
  if (!callbackURL) {
    return null;
  }
  const handle = randomBytes(32).toString('base64url');
  await keep(auth, 'callback', handle, url.pathname + url.search, CODE_LIFETIME_MILLIS);
  const target = new URL(callbackURL);
  toRoot(target);
  target.searchParams.set('amplifygen3_resume', handle);
  return new Response(null, { status: 302, headers: { location: target.href } });
}

/** Finishes the flow that a handle stands for, with the cookies of the client. */
async function resume(auth, request, { handle }) {
  const callback = await take(auth, 'callback', handle);
  if (!callback) {
    return invalidCode();
  }
  const headers = new Headers(request.headers);
  ['content-type', 'content-length'].forEach((name) => headers.delete(name));
  const response = await auth.handler(new Request(new URL(callback, request.url), { headers }));
  const location = response.headers.get('location');
  if (!location) {
    return response;
  }
  const resumed = Response.json({ redirectTo: new URL(location, request.url).href });
  response.headers.getSetCookie().forEach((cookie) => resumed.headers.append('set-cookie', cookie));
  return resumed;
}

function invalidCode() {
  return Response.json({ code: 'INVALID_CODE', message: 'The code is not valid, or has been used or has expired.' },
    { status: 400 });
}

/** Whether the client goes on to `path`: one on the origin it has landed on. */
function isPath(path, { origin }) {
  return path.startsWith('/') && !path.startsWith('//') && !/[\\\u0000-\u001f\u007f]/.test(path)
    && (!URL.canParse(origin) || (URL.canParse(path, origin) && new URL(path, origin).origin === origin
      && !new URL(path, origin).pathname.startsWith('//')));
}

/** Gives the cookies that a code stands for, once. */
async function exchange(auth, { code, verifier }) {
  const { cookies, challenge } = await take(auth, 'code', code) ?? {};
  if (!cookies || challenge
    && challenge !== createHash('sha256').update(String(verifier)).digest('base64url')) {
    return invalidCode();
  }
  const response = Response.json({ success: true });
  cookies.forEach((cookie) => response.headers.append('set-cookie', cookie));
  return response;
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
  if (process.env.FLOCI_KEY && request.headers[KEY] !== process.env.FLOCI_KEY) {
    return answer(response, 403, { code: 'FORBIDDEN' });
  }
  delete request.headers[KEY];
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
