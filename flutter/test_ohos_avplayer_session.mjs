// Run the production plugin with fake MediaKit/Flutter bindings. Node 24+.
// No media URLs are opened; the stub records the native call arguments.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { stripTypeScriptTypes } from 'node:module';
import { extractMethodArg, normalizeHeadersCaseInsensitive } from './ohos/entry/src/main/ets/plugins/OhosDynamicBridge.ts';

const source = readFileSync(new URL('./ohos/entry/src/main/ets/plugins/OhosAvPlayerPlugin.ets', import.meta.url), 'utf8');
const plugin = stripTypeScriptTypes(source.slice(source.indexOf('const METHOD_CHANNEL_NAME:'))
    .replace('export class OhosAvPlayerPlugin', 'class OhosAvPlayerPlugin')
    .replace('export default OhosAvPlayerPlugin;', ''), { mode: 'strip' });
const events = [];
class EventChannel {
  setStreamHandler(handler) {
    handler?.onListen(null, { success: payload => events.push(payload) });
  }
}
const callbacks = new Map();
const requests = [];
const delayed = Promise.withResolvers();
const av = {
  state: 'idle',
  on: (name, fn) => {
    assert(!callbacks.has(name), 'duplicate listener: ' + name);
    callbacks.set(name, fn);
  },
  off: name => callbacks.delete(name),
  prepare: () => delayed.promise,
  reset: async () => { av.state = 'idle'; },
  release: async () => { av.state = 'released'; },
  setMediaSource: async (source, strategy) => {
    requests.push({ source, strategy });
    if (strategy) throw Error('strategy unsupported');
    av.state = 'initialized';
  },
};
const media = {
  createAVPlayer: async () => av,
  createMediaSourceWithUrl: (url, headers) => ({url, headers, setMimeType(mime) {this.mime = mime;}}),
  AVMimeTypes: { APPLICATION_M3U8: 'application/x-mpegURL' },
  BufferingInfoType: { CACHED_DURATION: 1, BUFFERING_PERCENT: 2, BUFFERING_START: 3 },
};
const Plugin = new Function('media', 'EventChannel', 'extractMethodArg', 'normalizeHeadersCaseInsensitive',
    plugin + '\nreturn OhosAvPlayerPlugin;')(media, EventChannel, extractMethodArg, normalizeHeadersCaseInsensitive);
const instance = new Plugin();
instance.binaryMessenger = {};
instance.textureRegistry = {
  getTextureId: () => 4, registerTexture: () => ({getSurfaceId: () => 5}),
  unregisterTexture: () => {},
};
const invoke = (method, args) => new Promise((resolve, reject) =>
  instance.onMethodCall({method, args}, {success: resolve, error: (code, message) => reject(Error(code + ' ' + message))}));
const {playerId} = await invoke('create', {});
const headers = {'User-Agent': 'fixture', 'Referer': 'https://localhost/'};
const url = 'https://localhost/live.M3U8?fixture=1';
await invoke('open', {playerId, url, mediaGeneration: 1, headers});
assert.equal(requests.length, 2);
for (const req of requests) {
  assert.deepEqual(req.source.headers, headers);
  assert.equal(req.source.mime, media.AVMimeTypes.APPLICATION_M3U8);
}
const old = new Map(callbacks);
const prepare = old.get('stateChange')('initialized');
await invoke('open', {playerId, url, mediaGeneration: 2, headers: {'User-Agent':'second'}});
assert.deepEqual(requests.at(-1).source.headers, {'User-Agent':'second'});
events.length = 0;
delayed.reject(Error('stale prepare'));
await prepare;
old.get('timeUpdate')(17000);
old.get('durationUpdate')(360000);
old.get('bufferingUpdate')(3, 0);
old.get('videoSizeChange')(320, 180);
old.get('startRenderFrame')();
old.get('error')({code: 1, message: 'stale failure'});
await old.get('stateChange')('completed');
assert.equal(events.length, 0);
callbacks.get('durationUpdate')(360000);
callbacks.get('timeUpdate')(10000);
callbacks.get('bufferingUpdate')(1, 2000);
callbacks.get('bufferingUpdate')(2, 90);
callbacks.get('startRenderFrame')();
assert.equal(events.filter(e => e.type === 'position').at(-1).bufferedMs, 12000);
assert.equal(events.find(e => e.type === 'bufferingPercent').percent, 90);
assert.equal(events.at(-1).type, 'firstFrame');
assert(events.every(e => e.mediaGeneration === 2));
// Quick switching is a lifecycle test, not a timing benchmark or a device ANR test.
for (let generation = 3; generation <= 102; generation++) {
  const stale = new Map(callbacks);
  await invoke('open', {playerId, url, mediaGeneration: generation,
    headers: {'User-Agent': 'fixture-' + generation}});
  events.length = 0;
  stale.get('error')({code: 2, message: 'late'});
  stale.get('startRenderFrame')();
  stale.get('timeUpdate')(5000);
  await stale.get('stateChange')('completed');
  callbacks.get('startRenderFrame')();
  assert.deepEqual(events.map(e => [e.type, e.mediaGeneration]), [['firstFrame', generation]]);
  assert.deepEqual(requests.at(-1).source.headers, {'User-Agent': 'fixture-' + generation});
}
await invoke('dispose', {playerId});
assert.equal(callbacks.size, 0);
console.log('PASS: AVPlayer session isolation, 100 same-URL switches, header-safe HLS fallback, buffer clock and dispose');
