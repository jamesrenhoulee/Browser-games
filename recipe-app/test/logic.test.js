const test = require('node:test');
const assert = require('node:assert');
const L = require('../app/src/main/assets/logic.js');

test('scales ingredient lines', () => {
  const cases = [
    ['2 cups flour', 2, '4 cups flour'],
    ['1 cup sugar', 0.5, '½ cup sugar'],
    ['1 1/2 tsp salt', 2, '1 tbsp salt'],
    ['1½ cups milk', 3, '4½ cups milk'],
    ['¼ cup oil', 0.5, '2 tbsp oil'],
    ['1 tbsp honey', 0.5, '1½ tsp honey'],
    ['2 tbsp butter', 2, '¼ cup butter'],
    ['5 tbsp butter', 1.5, '7½ tbsp butter'],
    ['3 eggs', 2, '6 eggs'],
    ['1 egg', 1.5, '1½ egg'],
    ['2-3 cloves garlic', 2, '4-6 cloves garlic'],
    ['2 to 3 carrots', 2, '4 to 6 carrots'],
    ['1 (14 oz) can tomatoes', 2, '2 (14 oz) can tomatoes'],
    ['1 cup (240 ml) water', 2, '2 cups (480 ml) water'],
    ['120g flour', 2, '240 g flour'],
    ['500 g beef', 3, '1.5 kg beef'],
    ['1,000 ml stock', 0.5, '500 ml stock'],
    ['1 lb. pork', 2, '2 lb pork'],
    ['1 cup plus 2 tbsp flour', 2, '2 cups plus ¼ cup flour'],
    ['200g/7oz chocolate', 2, '400 g/14 oz chocolate'],
    ['1 large onion', 2, '2 large onion'],
    ['salt to taste', 4, 'salt to taste'],
  ];
  for (const [line, f, want] of cases) assert.strictEqual(L.scaleIngredient(line, f), want, `${line} x${f}`);
  assert.strictEqual(L.scaleIngredient('1 1/2 tsp. salt', 1), '1 1/2 tsp. salt');
});

test('finds timers', () => {
  assert.deepStrictEqual(L.findTimers('Bake 20-25 minutes, rest 1 hour 30 min.').map(t => t.seconds), [1200, 5400]);
  assert.deepStrictEqual(L.findTimers('Heat oven to 350 degrees.'), []);
});

test('imports schema.org recipes', () => {
  const r = L.parseRecipe(['not json', JSON.stringify({ '@graph': [{ '@type': 'WebPage' }, {
    '@type': ['Recipe'], name: 'Mac &amp; Cheese', recipeYield: ['4', '4 servings'], totalTime: 'PT1H5M',
    recipeIngredient: ['2 cups <b>pasta</b>'], image: [{ url: 'https://x/y.jpg' }],
    recipeInstructions: [{ '@type': 'HowToSection', name: 'Sauce', itemListElement: [{ text: 'Melt.' }] }, 'Serve.'],
  }] })]);
  assert.deepStrictEqual(r, { title: 'Mac & Cheese', servings: 4, ingredients: ['2 cups pasta'], steps: ['Sauce:', 'Melt.', 'Serve.'],
    prepTime: '', cookTime: '', totalTime: '1 hr 5 min', image: 'https://x/y.jpg' });
  assert.strictEqual(L.parseRecipe(['{"@type":"Article"}']), null);
});

test('pulls the URL out of shared text', () => {
  assert.strictEqual(L.firstUrl('Best soup! https://a.com/soup).'), 'https://a.com/soup');
});
