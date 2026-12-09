const test = require('node:test');
const assert = require('node:assert/strict');
const { extractToc } = require('./toc.js');

test('skips fenced headings and deduplicates slugs', () => {
  const md = [
    '# Getting Started!',
    '```bash',
    '# Not a heading',
    '```',
    '## Overview',
    '~~~python',
    '## Also ignored',
    '~~~',
    '### Overview',
    '#### Ignored level 4'
  ].join('\n');
  assert.deepEqual(extractToc(md), [
    { level: 1, text: 'Getting Started!', slug: 'getting-started' },
    { level: 2, text: 'Overview', slug: 'overview' },
    { level: 3, text: 'Overview', slug: 'overview-1' }
  ]);
});
