import assert from 'node:assert/strict';
import test from 'node:test';
import '../javascript/index.js';

test('Home discovery and fallback search', async () => {
  const song = {id:'song1',type:'song',title:'Public song'};
  const artist = {id:'artist1',type:'artist',title:'Public artist'};
  let emptyLaunch = false;
  const callbacks = {};
  const calls = [];
  await globalThis.plugin.init({
    settings:{get:async () => true},
    home: value => { callbacks.home = value; },
    search: (_,value) => { callbacks.search = value; },
    metadataSource() {}, catalog() {}, audioSource: (_, __, fn) => { callbacks.audio = fn; },
    http: async request => {
      const url = new URL(request.url);
      const call = url.searchParams.get('__call');
      calls.push(call);
      assert.equal(url.origin,'https://www.jiosaavn.com');
      assert.equal(url.pathname,'/api.php');
      let data;
      switch (call) {
        case 'webapi.getLaunchData':
          assert.equal(request.headers.Cookie,'L=english');
          data = emptyLaunch ? {} : {modules:{main:{title:'Discover'}},main:[song,artist]};
          break;
        case 'content.getTrending':
          assert.equal(url.searchParams.get('entity_language'),'english');
          data = [song];
          break;
        case 'search.getResults':
          data = {results:[{...song,subtitle:'Found artist',duration:'180',more_info:{vlink:'https://jiotunepreview.jio.com/fixture.mp3'}}]};
          break;
        case 'autocomplete.get':
          assert.equal(url.searchParams.get('query'),'one & two');
          assert.equal(url.searchParams.has('api_version'),false);
          data = {songs:{data:[{...song,description:'Found artist'}]},artists:{data:[artist]}};
          break;
        default:
          return {status:503,body:''};
      }
      return {status:200,body:JSON.stringify(data)};
    }
  });
  try {
    const home = () => callbacks.home({language:'en-GB',country:'GB'});
    assert.deepEqual((await home()).map(shelf => shelf.title),['Discover']);
    emptyLaunch = true;
    assert.deepEqual((await home()).map(shelf => shelf.title),['Trending songs']);
    emptyLaunch = false;
    calls.length = 0;
    assert.deepEqual(await callbacks.search({query:'isrc:USAT21903756'}), {tracks:[]});
    assert.equal(calls.length, 0);
    const preview = await callbacks.audio({
      identity:{canonicalId:'foreign:1'},
      quality:{},
      configuration:{track:{title:'Public song',artist:'Found artist',durationMillis:180000}}
    });
    assert.equal(preview.stream.locator, 'https://jiotunepreview.jio.com/fixture.mp3');
    assert.equal(calls.filter(c => c === 'song.getDetails').length, 0);
  } finally {
    globalThis.plugin.dispose();
  }
});

test('cold full audio uses one lookup and skips preview settings', async () => {
  const settings = [];
  const calls = [];
  let resolveAudio;
  const song = {id:'cold_1',title:'Fixture',subtitle:'Public artist',more_info:{
    duration:'153',
    encrypted_media_url:'ID2ieOjCrwfgWvL5sXl4B1ImC5QfbsDyLua0iHl+uHMw7bp0GUZ3iYPzFaL/aK97',
    '320kbps':true
  }};
  await globalThis.plugin.init({
    settings:{get:async key => { settings.push(key); return true; }},
    home() {}, search() {}, metadataSource() {}, catalog() {},
    audioSource: (_, __, handler) => { resolveAudio = handler; },
    http: async request => {
      const url = new URL(request.url);
      calls.push(url.searchParams.get('__call'));
      assert.equal(url.searchParams.get('pids'),'cold_1');
      return {status:200,body:JSON.stringify({songs:[song]})};
    }
  });
  try {
    const result = await resolveAudio({
      identity:{canonicalId:'jiosaavn:track:cold_1'},
      quality:{maxBitrate:48000}
    });
    assert.equal(result.stream.locator,'https://aac.saavncdn.com/123/fixture_48.mp4');
    assert.equal(result.stream.bitrate,48000);
    assert.deepEqual(calls,['song.getDetails']);
    assert.deepEqual(settings,['regionalCatalog']);
  } finally {
    globalThis.plugin.dispose();
  }
});
