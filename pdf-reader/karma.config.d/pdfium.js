// The web tests (-PpdfWebE2e=true): pdfium_glue.mjs starts `new Worker('pdfium_worker.mjs')`
// and the worker loads pdfium_runtime.mjs and pdfium.wasm next to it, all from the page root,
// while Karma serves the test bundle's resources under /base/kotlin/.
// No backslash in this file: the Kotlin plugin inlines it into a generated config.
config.files.push({ pattern: 'kotlin/pdfium*', included: false, served: true, watched: false });
config.proxies = Object.assign({}, config.proxies, {
    '/pdfium_worker.mjs': '/base/kotlin/pdfium_worker.mjs',
    '/pdfium_runtime.mjs': '/base/kotlin/pdfium_runtime.mjs',
    '/pdfium.wasm': '/base/kotlin/pdfium.wasm',
});
config.mime = Object.assign({}, config.mime, { 'application/wasm': ['wasm'], 'text/javascript': ['mjs'] });
// The race and fuzz tests run for minutes: no per-test timeout from Mocha (runTest keeps its own).
config.client = config.client || {};
config.client.mocha = Object.assign({}, config.client.mocha, { timeout: 0 });
config.browserNoActivityTimeout = 15 * 60 * 1000;
