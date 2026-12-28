import assert from 'node:assert/strict';
import { test } from 'node:test';
import { plantHeading, plantTitle } from '../src/lib/plant-title.ts';

const id = '12345678-4321-4321-8123-123456789012';

test('compact plant labels only split the matching trailing reference', () => {
 const title = 'Strain #3 · #87654321';
 assert.deepEqual(plantHeading({ id, name: title + ' · #12345678' }), { title, reference: id });
 assert.deepEqual(plantHeading({ id, name: title }), { title });
 assert.equal(plantTitle({ id, name: 'Strain · #12345678 extra' }), 'Strain · #12345678 extra');
});

test('an explicit plant name takes precedence over a reference-like suffix', () => {
 const name = 'Plant · #12345678';
 assert.deepEqual(plantHeading({ id, name, givenName: name }), { title: name });
});
