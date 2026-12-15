import assert from 'node:assert/strict';
import { test } from 'node:test';
import type { TrichomeAnalysis } from '../src/lib/trichome-analysis';
import { MAX_OBSERVATIONS, openTrichomeHistory } from '../src/lib/trichome-history.ts';

const image = 'data:image/jpeg;base64,/9j/2Q==';
const analysis: TrichomeAnalysis = { heads: [], quality: 'insufficient', issue: 'blur', stage: null };
const passphrase = 'fictional test phrase';

// Keep the real Web Crypto implementation. IndexedDB is exercised in the browser.
function memoryPhotos() {
  type Storage = NonNullable<Parameters<typeof openTrichomeHistory>[3]>;
  type Record = Awaited<ReturnType<Storage['read']>>[number];
  const rows = new Map<string, Record>();
  const storage: Storage = {
    async read() { return [...rows.values()]; },
    async write(_scope, ids, change) {
      if (ids.length !== rows.size || ids.some(id => !rows.has(id))) {
        throw new DOMException('History changed', 'InvalidStateError');
      }
      if (typeof change === 'string') rows.delete(change);
      else rows.set(change.id, structuredClone(change));
    },
  };
  return { rows, storage };
}

test('local observations protect the photo and analysis against disclosure, tampering and scope changes', async () => {
  const { rows, storage } = memoryPhotos();
  const open = (account = 'reader', plant = 'plant', password = passphrase) =>
    openTrichomeHistory(account, plant, password, storage);
  await assert.rejects(open('', 'plant'), TypeError);
  await assert.rejects(open('reader', ''), TypeError);
  await assert.rejects(open('reader', 'plant', 'short'), RangeError);
  const history = await open();
  assert.equal(rows.size, 0);
  await assert.rejects(history.save('https://example.test/photo', analysis), TypeError);
  const [entry] = await history.save(image, analysis);
  const record = rows.get(entry.id)!;
  assert.equal(JSON.stringify(record).includes(image), false);
  assert.equal(Buffer.from(record.ciphertext).includes('insufficient'), false);
  assert.deepEqual((await open()).entries, [entry]);
  // The fake store deliberately returns the same ciphertext for every scope.
  await assert.rejects(open('other'), { name: 'OperationError' });
  await assert.rejects(open('reader', 'second'), { name: 'OperationError' });
  await assert.rejects(open('reader', 'plant', 'incorrect phrase'), { name: 'OperationError' });
  new Uint8Array(record.ciphertext)[0] ^= 1;
  await assert.rejects(open(), { name: 'OperationError' });
});

test('failed or concurrent writes preserve observations, and history never evicts older photos silently', async () => {
  const { rows, storage } = memoryPhotos();
  const open = () => openTrichomeHistory('reader', 'plant', passphrase, storage);
  const history = await open();
  const stale = await open();
  const [first] = await history.save(image, analysis);
  await assert.rejects(stale.save(image, analysis), { name: 'InvalidStateError' });
  assert.deepEqual(stale.entries, []);
  for (let i = 1; i < MAX_OBSERVATIONS; i++) await history.save(image, analysis);
  await assert.rejects(history.save(image, analysis), RangeError);
  assert.equal(history.entries.at(-1)?.id, first.id);
  assert.equal(rows.size, MAX_OBSERVATIONS);
  const reopened = await open();
  await assert.rejects(reopened.remove('missing'), RangeError);
  for (const entry of reopened.entries) await reopened.remove(entry.id);
  assert.equal(rows.size, 0);
  const savedAgain = await reopened.save(image, analysis);
  assert.deepEqual((await open()).entries, savedAgain);
});
