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
    config.proxies = Object.assign(config.proxies || {}, { '/fixtures/': '/absolute' + unix + '/' });
}
config.customLaunchers = Object.assign(config.customLaunchers || {}, {
    ChromeHeadlessMedia: { base: 'ChromeHeadless', flags: ['--autoplay-policy=no-user-gesture-required', '--disable-background-timer-throttling', '--disable-renderer-backgrounding', '--disable-backgrounding-occluded-windows'] },
});
config.browsers = ['ChromeHeadlessMedia'];
config.client = config.client || {};
// A scenario name prefix (-PmediaScenario), read by WebConformanceTest.
config.client.mediaScenario = process.env.NUCLEUS_MEDIA_SCENARIO || '';
config.client.mocha = Object.assign(config.client.mocha || {}, { timeout: 900000 });
config.browserNoActivityTimeout = 900000;
