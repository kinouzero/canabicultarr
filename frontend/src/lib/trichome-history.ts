import type { TrichomeAnalysis } from './trichome-analysis';

export const MAX_OBSERVATIONS = 20;

export interface TrichomeObservation {
  id: string;
  savedAt: string;
  image: string;
  analysis: TrichomeAnalysis;
}

interface EncryptedPhoto {
  id: string;
  salt: Uint8Array<ArrayBuffer>;
  iv: Uint8Array<ArrayBuffer>;
  ciphertext: ArrayBuffer;
}

const encoder = new TextEncoder();
const storeName = 'observations';

async function transaction<T>(mode: IDBTransactionMode, run: (store: IDBObjectStore) => IDBRequest<T>) {
  const db = await new Promise<IDBDatabase>((resolve, reject) => {
    const request = indexedDB.open('canabicultarr-trichomes', 1);
    request.onupgradeneeded = () => {
      request.result.createObjectStore(storeName, { keyPath: ['scope', 'id'] }).createIndex('scope', 'scope');
    };
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
  });
  try {
    return await new Promise<T>((resolve, reject) => {
      const tx = db.transaction(storeName, mode);
      tx.onabort = () => reject(tx.error ?? new DOMException('History changed', 'InvalidStateError'));
      const request = run(tx.objectStore(storeName));
      tx.oncomplete = () => resolve(request.result);
    });
  } finally {
    db.close();
  }
}

function historyScope(accountId: string, plantId: string) {
  if (!accountId || !plantId) throw new TypeError('Missing observation owner');
  return JSON.stringify([accountId, plantId]);
}

function validateImage(image: string) {
  if (!image.startsWith('data:image/jpeg;base64,')) throw new TypeError('Expected a local JPEG');
}

export async function hasTrichomeHistory(accountId: string, plantId: string) {
  const scope = historyScope(accountId, plantId);
  return (await transaction('readonly', store => store.index('scope').count(scope))) > 0;
}

const photos = {
  read(scope: string): Promise<EncryptedPhoto[]> {
    return transaction('readonly', store => store.index('scope').getAll(scope, MAX_OBSERVATIONS + 1));
  },
  async write(scope: string, ids: string[], change: EncryptedPhoto | string) {
    // Compare IDs in the write transaction so concurrent tabs cannot mix passphrases or exceed the cap.
    await transaction('readwrite', store => {
      const request = store.index('scope').getAllKeys(scope, MAX_OBSERVATIONS + 1);
      request.onsuccess = () => {
        const keys = request.result;
        const matches = (key: IDBValidKey) => Array.isArray(key) && ids.some(id => id === key[1]);
        if (keys.length !== ids.length || !keys.every(matches)) {
          store.transaction.abort();
        } else if (typeof change === 'string') {
          store.delete([scope, change]);
        } else {
          store.add({ scope, ...change });
        }
      };
      return request;
    });
  },
};

export async function openTrichomeHistory(accountId: string, plantId: string, passphrase: string, storage = photos) {
  const scope = historyScope(accountId, plantId);
  if (passphrase.length < 12 || passphrase.length > 256) throw new RangeError('Invalid passphrase');
  const records = await storage.read(scope);
  if (records.length > MAX_OBSERVATIONS) throw new RangeError('Oversized observation history');
  const salt = records[0]?.salt ?? crypto.getRandomValues(new Uint8Array(16));
  const material = await crypto.subtle.importKey('raw', encoder.encode(passphrase), 'PBKDF2', false, ['deriveKey']);
  const key = await crypto.subtle.deriveKey(
    { name: 'PBKDF2', salt, iterations: 600_000, hash: 'SHA-256' },
    material, { name: 'AES-GCM', length: 256 }, false, ['encrypt', 'decrypt'],
  );
  const parameters = (id: string, iv: Uint8Array<ArrayBuffer>) => ({
    name: 'AES-GCM', iv, additionalData: encoder.encode(JSON.stringify([scope, id])),
  });

  let entries: TrichomeObservation[] = [];
  for (const { id, iv, ciphertext } of records) {
    const bytes = await crypto.subtle.decrypt(parameters(id, iv), key, ciphertext);
    const { image, savedAt, analysis } = JSON.parse(new TextDecoder().decode(bytes));
    validateImage(image);
    if (!Number.isFinite(Date.parse(savedAt)) || !Array.isArray(analysis?.heads)) throw new TypeError('Invalid observation');
    entries.push({ id, image, savedAt, analysis });
  }
  entries.sort((a, b) => Date.parse(b.savedAt) - Date.parse(a.savedAt));

  return {
    get entries() { return entries; },
    async save(image: string, analysis: TrichomeAnalysis) {
      const previous = entries;
      if (previous.length >= MAX_OBSERVATIONS) throw new RangeError('Observation history full');
      validateImage(image);
      const id = crypto.randomUUID();
      const savedAt = new Date().toISOString();
      const iv = crypto.getRandomValues(new Uint8Array(12));
      const bytes = encoder.encode(JSON.stringify({ image, savedAt, analysis }));
      const ciphertext = await crypto.subtle.encrypt(parameters(id, iv), key, bytes);
      await storage.write(scope, previous.map(row => row.id), { id, salt, iv, ciphertext });
      entries = [{ id, savedAt, image, analysis }, ...previous];
      return entries;
    },
    async remove(id: string) {
      if (!entries.some(row => row.id === id)) throw new RangeError('Unknown observation');
      await storage.write(scope, entries.map(row => row.id), id);
      entries = entries.filter(row => row.id !== id);
      return entries;
    },
  };
}
