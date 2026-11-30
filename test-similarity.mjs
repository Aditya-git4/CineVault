// Test dice similarity for problematic titles
function diceSimilarity(a, b) {
  if (!a || !b) return 0;
  if (a === b) return 1;
  if (a.length < 2 || b.length < 2) return 0;
  const bigrams = new Map();
  for (let i = 0; i < a.length - 1; i++) {
    const bg = a.slice(i, i + 2);
    bigrams.set(bg, (bigrams.get(bg) || 0) + 1);
  }
  let overlap = 0;
  for (let i = 0; i < b.length - 1; i++) {
    const bg = b.slice(i, i + 2);
    const count = bigrams.get(bg) || 0;
    if (count > 0) {
      overlap++;
      bigrams.set(bg, count - 1);
    }
  }
  return (2 * overlap) / (a.length + b.length - 2);
}

function normalizeTitle(input) {
  return String(input || '')
    .normalize('NFKD')
    .replace(/[\u0300-\u036f]/g, '')
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, ' ')
    .trim();
}

const tests = [
  ['mushoku tensei', 'mushoku tensei jobless reincarnation'],
  ['86 eighty six', '86 eighty six'],
  ['86 eighty six', '86: eighty six'],
  ['cyberpunk edgerunners', 'cyberpunk edgerunners'],
  ['cyberpunk edgerunners', 'cyberpunk: edgerunners'],
  ['vinland saga', 'vinland saga'],
  ['tokyo revengers', 'tokyo revengers'],
  ['demon slayer', 'demon slayer kimetsu no yaiba'],
];

for (const [a, b] of tests) {
  const na = normalizeTitle(a);
  const nb = normalizeTitle(b);
  const sim = diceSimilarity(na, nb);
  console.log('sim("' + na + '", "' + nb + '") = ' + sim.toFixed(4));
}