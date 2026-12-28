import { readFile, writeFile } from 'node:fs/promises';
import chevronLeft from '@iconify-icons/lucide/chevron-left';
import chevronRight from '@iconify-icons/lucide/chevron-right';
import { appIcons } from '../src/lib/app-icons.ts';

// Apple builds consume this snapshot without installing the web toolchain.
const target = new URL('../../native/icons/web.json', import.meta.url);
const vectors = {};
for (const [name, { width, height, body }] of Object.entries({ ...appIcons, chevronLeft, chevronRight })) {
  vectors[name] = `<svg xmlns="http://www.w3.org/2000/svg" width="${width}" height="${height}" viewBox="0 0 ${width} ${height}">${body.replaceAll('currentColor', '#000')}</svg>`;
}
const data = JSON.stringify(vectors, null, 2) + '\n';
if (process.argv.includes('--check')) {
  if (await readFile(target, 'utf8') !== data) throw new Error('Refresh the Apple icons with npm run icons:apple');
} else {
  await writeFile(target, data);
}
