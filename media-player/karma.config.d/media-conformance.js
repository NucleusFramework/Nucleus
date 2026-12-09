// The web conformance runner (WebConformanceTest, -PmediaWebE2e=true): the shared fixtures
// served at /fixtures/, Chrome allowed to play with sound without a user gesture, and no
// per-test timeout (a scenario waits on real media for seconds).
// No backslash in this file: the Kotlin plugin inlines it into a generated config.
const path = require('path');
const fixtures = process.env.NUCLEUS_MEDIA_FIXTURES;
if (fixtures) {
    const backslash = String.fromCharCode(92);
    const unix = fixtures.split(backslash).join('/');
    config.files.push({ pattern: unix + '/*.*', included: false, served: true, watched: false, nocache: true });
    // Smooth Streaming: a manifest and fragments without extensions, in a tree.
    config.files.push({ pattern: unix + '/*.ism/**', included: false, served: true, watched: false, nocache: true });
    config.proxies = Object.assign(config.proxies || {}, { '/fixtures/': '/absolute' + unix + '/' });
}
config.customLaunchers = Object.assign(config.customLaunchers || {}, {
    // -PmediaWebHeadful=true: a visible Chrome (headless Chrome on macOS reads no frame back).
    ChromeHeadlessMedia: { base: process.env.NUCLEUS_MEDIA_HEADFUL === 'true' ? 'Chrome' : 'ChromeHeadless', flags: ['--autoplay-policy=no-user-gesture-required', '--disable-background-timer-throttling', '--disable-renderer-backgrounding', '--disable-backgrounding-occluded-windows'] },
});
config.browsers = ['ChromeHeadlessMedia'];
// /fixtures/auth/<fixture>: the fixture, only with the conformance header (the headers-* scenarios).
config.plugins = (config.plugins || ['karma-*']).concat([{
    'middleware:nucleusAuth': ['factory', function () {
        return function (req, res, next) {
            // /fixtures/__offline/on|off: every fixture answered 503 while on (offline scenarios).
            if (req.url.startsWith('/fixtures/__offline/')) {
                global.nucleusOffline = req.url.endsWith('/on');
                res.statusCode = 204;
                return res.end();
            }
            if (global.nucleusOffline && req.url.startsWith('/fixtures/')) {
                res.statusCode = 503;
                return res.end();
            }
            const prefix = '/fixtures/auth/';
            if (req.url.startsWith(prefix)) {
                if (req.headers['x-nucleus-token'] !== 'conformance') {
                    res.statusCode = 403;
                    return res.end();
                }
                req.url = '/fixtures/' + req.url.substring(prefix.length);
            }
            const signed = { '/fixtures/manifest?sig=hls%2Ftest': 'hls.m3u8', '/fixtures/manifest?sig=dash%2Ftest': 'dash.mpd' };
            const manifest = signed[req.url];
            if (manifest) {
                res.setHeader('Content-Type', 'application/octet-stream');
                return res.end(require('fs').readFileSync(path.join(fixtures, manifest)));
            }
            next();
        };
    }],
}]);
config.beforeMiddleware = (config.beforeMiddleware || []).concat(['nucleusAuth']);
config.client = config.client || {};
// A scenario name prefix (-PmediaScenario), read by WebConformanceTest.
config.client.mediaScenario = process.env.NUCLEUS_MEDIA_SCENARIO || '';
config.client.mocha = Object.assign(config.client.mocha || {}, { timeout: 900000 });
config.browserNoActivityTimeout = 900000;
