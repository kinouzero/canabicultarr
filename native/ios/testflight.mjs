// The only Apple write allowed here is adding one processed build to its existing internal group.
import { createPrivateKey, sign } from 'node:crypto';
import { appendFileSync } from 'node:fs';
import { setTimeout as sleep } from 'node:timers/promises';
import pkg from '../../frontend/package.json' with { type: 'json' };

const api = 'https://api.appstoreconnect.apple.com/v1/';
const version = pkg.version.split('-')[0];

export function checkRelease(env) {
  if (env.GITHUB_ACTIONS !== 'true' || env.GITHUB_EVENT_NAME !== 'push' ||
      env.GITHUB_REF !== 'refs/tags/v' + pkg.version || env.IOS_TESTFLIGHT_ENABLED !== 'true') {
    throw new Error('TestFlight requires an enabled release and a matching pushed version tag.');
  }
  if (env.IOS_BUNDLE_ID !== 'app.canabicultarr.mobile') {
    throw new Error('Check IOS_BUNDLE_ID in the testflight environment.');
  }
}

function encode(value) {
  return Buffer.from(JSON.stringify(value)).toString('base64url');
}

export function appleClient(env) {
  if (!/^[A-Z0-9]{10}$/.test(env.ASC_KEY_ID ?? '') ||
      !/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i.test(env.ASC_ISSUER_ID ?? '')) {
    throw new Error('Check ASC_KEY_ID and ASC_ISSUER_ID in the testflight environment.');
  }
  let key;
  try {
    key = createPrivateKey(env.ASC_PRIVATE_KEY.trim());
    if (key.asymmetricKeyDetails?.namedCurve !== 'prime256v1') throw new Error();
  } catch {
    throw new Error('Configure ASC_PRIVATE_KEY with the complete team API key.');
  }
  return async (resource, query = {}, body) => {
    const url = new URL(resource, api);
    if (url.origin !== new URL(api).origin || !url.pathname.startsWith('/v1/')) throw new Error('Invalid Apple API URL.');
    url.search = new URLSearchParams(query);
    const now = Math.floor(Date.now() / 1000);
    const jwt = encode({ alg: 'ES256', kid: env.ASC_KEY_ID, typ: 'JWT' }) + '.' +
      encode({ iss: env.ASC_ISSUER_ID, iat: now, exp: now + 300, aud: 'appstoreconnect-v1' });
    const signature = sign('sha256', Buffer.from(jwt), { key, dsaEncoding: 'ieee-p1363' });
    const response = await fetch(url, {
      method: body ? 'POST' : 'GET', redirect: 'error', signal: AbortSignal.timeout(30000),
      headers: { Authorization: 'Bearer ' + jwt + '.' + signature.toString('base64url'), 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
    });
    if (!response.ok) throw new Error('App Store Connect returned HTTP ' + response.status + ' for ' + url.pathname);
    if (response.status === 204) return;
    return response.json();
  };
}

function resourceId(id) {
  if (typeof id !== 'string' || !/^[a-zA-Z0-9-]{1,100}$/.test(id)) throw new Error('Invalid Apple resource ID.');
  return id;
}

function buildFilter(app) {
  return { 'filter[app]': app, 'filter[preReleaseVersion.platform]': 'IOS', 'filter[preReleaseVersion.version]': version };
}

async function checkGroup(request, app, group) {
  const { data } = await request('betaGroups', {
    'filter[app]': resourceId(app), 'filter[id]': resourceId(group), 'filter[isInternalGroup]': 'true', limit: 2,
  });
  if (data.length !== 1 || data[0].id !== group || data[0].attributes.isInternalGroup !== true) {
    throw new Error('Check IOS_INTERNAL_GROUP_ID. The group must be internal and belong to this app.');
  }
}

export async function plan(request, bundle, group) {
  const { data } = await request('apps', { 'filter[bundleId]': bundle, limit: 2 });
  if (data.length !== 1 || data[0].attributes.bundleId !== bundle) throw new Error('Check the App Store Connect app and team.');
  const app = resourceId(data[0].id);
  await checkGroup(request, app, group);
  let latest = 0;
  // Transfers can reserve numbers before Apple has finished processing the build.
  for (const [path, filters, field] of [
    ['builds', buildFilter(app), 'version'],
    ['apps/' + app + '/buildUploads', { 'filter[platform]': 'IOS', 'filter[cfBundleShortVersionString]': version }, 'cfBundleVersion'],
  ]) {
    const query = { ...filters, limit: 200 };
    const cursors = new Set();
    for (;;) {
      const page = await request(path, query);
      for (const row of page.data) {
        const value = row.attributes[field];
        if (typeof value !== 'string' || !/^[0-9]+(?:\.[0-9]+){0,2}$/.test(value)) throw new Error('Invalid Apple build number.');
        latest = Math.max(latest, Number(value.split('.')[0]));
      }
      if (!page.links?.next) break;
      const cursor = new URL(page.links.next).searchParams.get('cursor');
      if (!cursor || cursors.has(cursor) || cursors.size >= 100) throw new Error('Invalid Apple pagination cursor.');
      cursors.add(cursor);
      query.cursor = cursor;
    }
  }
  if (latest >= 9999) throw new Error('No more single-component build numbers available.');
  return { app, group, number: String(latest + 1) };
}

export async function distribute(request, { app, group, number }, pause = sleep) {
  if (!/^[1-9]\d{0,3}$/.test(number ?? '')) throw new Error('Invalid TestFlight build number.');
  await checkGroup(request, app, group);
  const filters = { ...buildFilter(app), 'filter[version]': number, include: 'buildBetaDetail', limit: 2 };
  let assigned = false;
  for (let attempt = 0; attempt < 70; attempt++) {
    if (attempt) await pause(30000);
    const result = await request('builds', filters);
    if (!result.data.length) continue;
    const [build] = result.data;
    const info = build.attributes;
    if (result.data.length !== 1 || info.version !== number || info.expired ||
        ['INVALID', 'FAILED'].includes(info.processingState)) throw new Error('Invalid, expired or ambiguous Apple build.');
    const state = result.included?.find(row => row.type === 'buildBetaDetails')?.attributes.internalBuildState;
    if (state === 'MISSING_EXPORT_COMPLIANCE') throw new Error('Answer the export compliance questions in App Store Connect, then rerun the failed job.');
    if (['PROCESSING_EXCEPTION', 'EXPIRED'].includes(state)) throw new Error('Apple could not process this build.');
    if (info.processingState !== 'VALID' || !['READY_FOR_BETA_TESTING', 'IN_BETA_TESTING'].includes(state)) continue;
    const id = resourceId(build.id);
    // Apple rejects filter[app] together with filter[builds]. The app was checked above.
    const membership = await request('betaGroups', { 'filter[id]': group, 'filter[builds]': id });
    if (membership.data.some(row => row.id === group && row.attributes.isInternalGroup === true)) {
      if (state === 'IN_BETA_TESTING') return;
    } else if (!assigned) {
      await request('builds/' + id + '/relationships/betaGroups', {}, { data: [{ type: 'betaGroups', id: group }] });
      assigned = true;
    }
  }
  throw new Error('TestFlight is not ready yet. Check processing and rerun the failed job.');
}

if (import.meta.main) {
  const env = process.env;
  checkRelease(env);
  const request = appleClient(env);
  if (process.argv[2] === 'prepare') {
    const target = await plan(request, env.IOS_BUNDLE_ID, env.IOS_INTERNAL_GROUP_ID);
    for (const [name, value] of Object.entries(target)) appendFileSync(env.GITHUB_OUTPUT, name + '=' + value + '\n');
    console.log('Prepared iOS ' + version + ' (' + target.number + ') for internal testing.');
  } else if (process.argv[2] === 'distribute') {
    await distribute(request, { app: env.IOS_APP_ID, group: env.IOS_GROUP_ID, number: env.IOS_BUILD_NUMBER });
    appendFileSync(env.GITHUB_STEP_SUMMARY, 'TestFlight · iOS ' + version + ' (' + env.IOS_BUILD_NUMBER + ') · Internal testing ✓\n');
  } else throw new Error('Use prepare or distribute.');
}
