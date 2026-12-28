// Compact API rows and offline drafts only carry the combined display name.
export function splitPlantLabel(id, name) {
  const suffix = ' · #' + id.slice(0, 8);
  return name.endsWith(suffix) && name.length > suffix.length
    ? { title: name.slice(0, -suffix.length), reference: id }
    : { title: name };
}
