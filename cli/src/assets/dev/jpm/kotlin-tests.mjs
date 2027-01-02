/**
 * Runs the tests of a Kotlin program for JavaScript or WebAssembly on Node.js, and reports them on stdout the way Kotlin's
 * own runners for the other targets do: node kotlin-tests.mjs <js|wasmJs|wasmWasi> <program> [<suite pattern>[#<test pattern>]...]
 */
import { readFile } from 'node:fs/promises';
import { pathToFileURL } from 'node:url';
import { setFlagsFromString } from 'node:v8';

const [target, program, ...filters] = process.argv.slice(2);
const escaped = { '|': '||', "'": "|'", '\n': '|n', '\r': '|r', '[': '|[', ']': '|]' };
const quote = (text) => String(text).replace(/[|'\n\r[\]]/g, (c) => escaped[c]);
const report = (event, values) => {
  const fields = Object.entries(values).map(([k, v]) => ` ${k}='${quote(v)}'`);
  process.stdout.write(`##teamcity[${event}${fields.join('')}]\n`);
};

const root = { suites: [], tests: [] };
let current = root;
const suite = (ignored) => (name, body) => {
  const outer = current;
  current = { name, ignored: ignored || outer.ignored, suites: [], tests: [] };
  outer.suites.push(current);
  try {
    body();
  } finally {
    current = outer;
  }
};
const test = (ignored) => (name, body) => current.tests.push({ name, body, ignored: ignored || current.ignored });

const pattern = (glob) => new RegExp(`^${glob.replace(/[.+^${}()|[\]\\]/g, '\\$&').replace(/\*/g, '.*').replace(/\?/g, '.')}$`);
const patterns = filters.map((f) => {
  const [suites, tests] = f.split('#');
  return { suites: pattern(suites), nested: pattern(`*.${suites}`), tests: tests ? pattern(tests) : null };
});
const selected = (path, name) =>
  patterns.length === 0 ||
  patterns.some((p) => (p.suites.test(path) || p.nested.test(path)) && (!p.tests || p.tests.test(name)));

const run = async (node, path) => {
  const tests = node.tests.filter((t) => selected(path, t.name));
  if (tests.length > 0) report('testSuiteStarted', { name: path });
  for (const { name, body, ignored } of tests) {
    if (ignored) {
      report('testIgnored', { name });
      continue;
    }
    report('testStarted', { name });
    const start = performance.now();
    try {
      await body();
    } catch (e) {
      report('testFailed', { name, message: e?.message ?? e, details: e?.stack ?? '' });
    }
    report('testFinished', { name, duration: Math.round(performance.now() - start) });
  }
  if (tests.length > 0) report('testSuiteFinished', { name: path });
  for (const s of node.suites) await run(s, path && s.name ? `${path}.${s.name}` : path || s.name);
};

if (target !== 'js') setFlagsFromString('--experimental-wasm-exnref');
if (target === 'wasmWasi') {
  const { WASI } = await import('node:wasi');
  const args = filters.flatMap((f) => ['--include', f.replace('#', '.')]);
  const wasi = new WASI({ version: 'preview1', args: ['node', 'tests', ...args], env: process.env });
  const module = await WebAssembly.compile(await readFile(program));
  const instance = await WebAssembly.instantiate(module, wasi.getImportObject());
  const { memory, _initialize, startUnitTests } = instance.exports;
  wasi.initialize({ exports: { memory } });
  _initialize?.();
  startUnitTests?.();
} else {
  if (target === 'wasmJs') globalThis.kotlinTest = {};
  Object.assign(globalThis, { describe: suite(false), xdescribe: suite(true), it: test(false), xit: test(true) });
  const module = await import(pathToFileURL(program).href);
  if (target === 'wasmJs') module.startUnitTests?.();
  await run(root, '');
}
