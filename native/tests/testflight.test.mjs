import assert from 'node:assert/strict';
import { generateKeyPairSync, verify } from 'node:crypto';
import test from 'node:test';
import pkg from '../../frontend/package.json' with { type: 'json' };
import { appleClient, checkRelease, distribute, plan } from '../ios/testflight.mjs';

const bundle = 'app.canabicultarr.mobile';
const release = {
  IOS_TESTFLIGHT_ENABLED: 'true', GITHUB_ACTIONS: 'true', GITHUB_EVENT_NAME: 'push',
  GITHUB_REF: 'refs/tags/v' + pkg.version, IOS_BUNDLE_ID: bundle,
};
const target = { app: '123', group: 'internal-1', number: '5' };
const groups = { data: [{ id: target.group, attributes: { name: 'Renamed', isInternalGroup: true } }] };
const apps = { data: [{ id: target.app, attributes: { bundleId: bundle } }] };
const build = (state, attributes) => ({
  data: [{ id: 'ios-5', attributes: { version: '5', processingState: 'VALID', expired: false, ...attributes } }],
  included: [{ type: 'buildBetaDetails', attributes: { internalBuildState: state } }],
});
const empty = { data: [] };
const next = { next: 'https://api.appstoreconnect.apple.com/v1/builds?cursor=p2' };
const instant = async ms => assert.equal(ms, 30000);

test('only an explicitly enabled push of this version can target the mobile app', () => {
  checkRelease(release);
  for (const change of [
    { GITHUB_ACTIONS: '' }, { IOS_TESTFLIGHT_ENABLED: undefined }, { GITHUB_EVENT_NAME: 'pull_request' },
    { GITHUB_EVENT_NAME: 'workflow_dispatch' }, { GITHUB_REF: 'refs/tags/v0.0.0-wrong' },
    { GITHUB_REF: 'refs/heads/master' }, { IOS_BUNDLE_ID: 'app.canabicultarr.prototype' },
  ]) assert.throws(() => checkRelease({ ...release, ...change }));
});

test('the team client signs a short-lived request to Apple and does not expose response bodies', async t => {
  const keys = generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
  const env = {
    ASC_KEY_ID: 'EXAMPLE123', ASC_ISSUER_ID: '00000000-0000-0000-0000-000000000001',
    ASC_PRIVATE_KEY: keys.privateKey.export({ type: 'pkcs8', format: 'pem' }),
  };
  const request = appleClient(env);
  assert.throws(() => appleClient({ ...env, ASC_PRIVATE_KEY: 'invalid' }), /ASC_PRIVATE_KEY/);
  const fetch = t.mock.method(globalThis, 'fetch', async (url, options) => {
    assert.equal(url.origin, 'https://api.appstoreconnect.apple.com');
    assert.equal(options.redirect, 'error');
    const [head, body, signature] = options.headers.Authorization.slice('Bearer '.length).split('.');
    assert.equal(JSON.parse(Buffer.from(head, 'base64url')).kid, env.ASC_KEY_ID);
    const claims = JSON.parse(Buffer.from(body, 'base64url'));
    assert.equal(claims.iss, env.ASC_ISSUER_ID);
    assert.equal(claims.aud, 'appstoreconnect-v1');
    assert.equal(claims.exp - claims.iat, 300);
    assert.ok(verify('sha256', Buffer.from(head + '.' + body), {
      key: keys.publicKey, dsaEncoding: 'ieee-p1363',
    }, Buffer.from(signature, 'base64url')));
    return options.method === 'POST' ? new Response(null, { status: 204 }) : new Response('private', { status: 403 });
  });
  await assert.rejects(request('https://example.org/v1/apps'), /Invalid Apple/);
  await assert.rejects(request('apps'), { message: 'App Store Connect returned HTTP 403 for /v1/apps' });
  await request('builds/ios-5/relationships/betaGroups', {}, { data: [] });
  assert.equal(fetch.mock.callCount(), 2);
});

test('numbering includes earlier pages, older dotted builds and uploads still being processed', async () => {
  const request = async (path, query) => {
    if (path === 'apps') return apps;
    if (path === 'betaGroups') {
      assert.equal(query['filter[app]'], target.app);
      assert.equal(query['filter[id]'], target.group);
      return groups;
    }
    if (path === 'builds') {
      assert.equal(query['filter[preReleaseVersion.version]'], pkg.version.split('-')[0]);
      assert.equal(query['filter[preReleaseVersion.platform]'], 'IOS');
      return query.cursor === 'p2' ? build('IN_BETA_TESTING', { version: '3.2' }) :
        { ...build('IN_BETA_TESTING', { version: '2' }), links: next };
    }
    assert.equal(path, 'apps/123/buildUploads');
    assert.equal(query['filter[platform]'], 'IOS');
    return { data: [{ attributes: { cfBundleVersion: '4' } }] };
  };
  assert.deepEqual(await plan(request, bundle, target.group), target);
  await assert.rejects(plan(async (path, query) => path === 'builds' ? { ...empty, links: next } :
    request(path, query), bundle, target.group), /cursor/);
});

test('missing, replaced, ambiguous and external groups stop before uploading or distributing', async () => {
  for (const data of [[], [...groups.data, ...groups.data], [{ ...groups.data[0], id: 'other' }],
    [{ id: target.group, attributes: { isInternalGroup: false } }]]) {
    const request = async (path, query, body) => {
      assert.equal(body, undefined);
      if (path === 'apps') return apps;
      assert.equal(path, 'betaGroups');
      return { data };
    };
    await assert.rejects(plan(request, bundle, target.group), /internal/);
    await assert.rejects(distribute(request, target, instant), /internal/);
  }
});

test('waits for processing and confirms access, including on a retry after assignment', async () => {
  const states = [empty, build('PROCESSING'), build('READY_FOR_BETA_TESTING'), build('READY_FOR_BETA_TESTING')];
  let assignments = 0;
  const request = async (path, query, body) => {
    if (path === 'builds') {
      assert.equal(query['filter[app]'], target.app);
      assert.equal(query['filter[version]'], target.number);
      return states.shift() ?? build('IN_BETA_TESTING');
    }
    if (path === 'betaGroups') {
      if (!query['filter[builds]']) return groups;
      // Apple returns HTTP 400 when app and builds filters are combined.
      assert.deepEqual(query, { 'filter[id]': target.group, 'filter[builds]': 'ios-5' });
      return states.length ? empty : groups;
    }
    assert.equal(path, 'builds/ios-5/relationships/betaGroups');
    assert.deepEqual(body, { data: [{ type: 'betaGroups', id: target.group }] });
    assignments++;
  };
  await distribute(request, target, instant);
  await distribute(request, target, instant);
  assert.equal(assignments, 1);
});

test('compliance, failed builds and timeouts never grant access', async () => {
  for (const [result, reason] of [
    [build('MISSING_EXPORT_COMPLIANCE'), /export compliance/],
    [build('PROCESSING_EXCEPTION'), /could not process/],
    [build('READY_FOR_BETA_TESTING', { processingState: 'FAILED' }), /Invalid/],
    [build('READY_FOR_BETA_TESTING', { version: '6' }), /Invalid/],
    [build('IN_BETA_TESTING', { expired: true }), /expired/],
    [empty, /not ready/],
  ]) {
    await assert.rejects(distribute(async (path, query, body) => {
      assert.equal(body, undefined);
      return path === 'betaGroups' ? groups : result;
    }, target, instant), reason);
  }
});
