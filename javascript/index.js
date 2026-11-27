/* Metrolist Project (C) 2026, GPL-3.0. See SOURCE for source attribution. */
import {catalogId,parseSong,parseAlbum,parseArtist,parsePlaylist} from './modules/catalog.js';
import {matchSongCandidate,resolveSongStream,trackSearchQueries} from './modules/media.js';
import {catalogUrl,catalogHeaders,catalogRoutingIp} from './modules/request.js';
import {homeShelves,itemsFor,languageCookie,shelf} from './modules/home.js';

const SONG_CACHE_TTL_MS = 15 * 60 * 1000;
const cache = new Map();
const matchCache = new Map();
let host;
let routingIp;

function hasMedia(value) {
  return Boolean(value && (value.encrypted_media_url || value.more_info?.encrypted_media_url));
}

function rememberSong(value, regionalCatalog) {
  const track = parseSong(value);
  if (!track || !hasMedia(value)) return;
  const key = String(regionalCatalog) + ':' + track.extras.jiosaavn;
  cache.delete(key);
  cache.set(key, {value, expires: Date.now() + SONG_CACHE_TTL_MS});
  while (cache.size > 512) cache.delete(cache.keys().next().value);
}

function rememberSongs(list, regionalCatalog) {
  if (!Array.isArray(list)) return;
  for (const item of list) rememberSong(item, regionalCatalog);
}

async function api(call, parameters, options = {}) {
  const regionalCatalog = options.regionalCatalog ?? await host.settings.get('regionalCatalog');
  const headers = catalogHeaders(regionalCatalog,routingIp);
  const cookie = options.language;
  if (cookie) headers.Cookie = cookie;
  const response = await host.http({url:catalogUrl(call,parameters,options.version),headers,maxBytes:2097152,timeoutMs:options.timeoutMs ?? 6500});
  if (response.status !== 200) throw Error('JioSaavn HTTP ' + response.status);
  const data = JSON.parse(response.body);
  if (!data || typeof data !== 'object') throw Error('Invalid JioSaavn response');
  return Array.isArray(data) ? {results:data} : data;
}

async function song(identity) {
  const id = catalogId(identity);
  if (!id) return null;
  const regionalCatalog = await host.settings.get('regionalCatalog');
  const key = String(regionalCatalog) + ':' + id;
  const existing = cache.get(key);
  if (existing && existing.expires > Date.now()) {
    cache.delete(key);
    cache.set(key, existing);
    return existing.value;
  }
  const data = await api('song.getDetails',{pids:id},{regionalCatalog,timeoutMs:10000});
  const value = (data.songs ?? []).find(candidate => String(candidate.id) === id && parseSong(candidate));
  if (value) {
    cache.set(key,{value,expires:Date.now()+SONG_CACHE_TTL_MS});
    while (cache.size > 512) cache.delete(cache.keys().next().value);
  }
  return value ?? null;
}

async function matchSong(trackMeta) {
  if (!trackMeta?.title) return null;
  const regionalCatalog = await host.settings.get('regionalCatalog');
  const mKey = String(regionalCatalog) + ':' + String(trackMeta.title).toLowerCase() + '|' + String(trackMeta.artist ?? '').toLowerCase() + '|' + Math.floor(Number(trackMeta.durationMillis ?? 0) / 1000);
  const existing = matchCache.get(mKey);
  if (existing && existing.expires > Date.now()) return existing.value;
  for (const query of trackSearchQueries(trackMeta)) {
    const data = await api('search.getResults', {q:query, n:'8', p:'1'}, {regionalCatalog, timeoutMs:4500});
    rememberSongs(data.results, regionalCatalog);
    const matched = matchSongCandidate(trackMeta, data.results);
    if (matched) {
      rememberSong(matched, regionalCatalog);
      matchCache.set(mKey, {value: matched, expires: Date.now() + SONG_CACHE_TTL_MS});
      while (matchCache.size > 256) matchCache.delete(matchCache.keys().next().value);
      return matched;
    }
  }
  return null;
}

async function discover(request) {
  const regionalCatalog = await host.settings.get('regionalCatalog');
  const language = languageCookie(request.language);
  let shelves = [];
  try {
    const data = await api('webapi.getLaunchData',{hl:request.language,gl:request.country},{regionalCatalog,language});
    for (const [key, module] of Object.entries(data?.modules ?? {})) {
      const list = Array.isArray(data[key]) ? data[key] : data[module?.source];
      rememberSongs(list, regionalCatalog);
    }
    shelves = homeShelves(data);
  } catch {}
  if (shelves.length) return shelves;
  const trending = await api('content.getTrending',{entity_type:'song',entity_language:language.slice(2).split(',')[0]},{regionalCatalog});
  rememberSongs(trending.results, regionalCatalog);
  const items = itemsFor(trending.results,'song').slice(0,30);
  if (!items.length) throw Error('JioSaavn returned no Home shelves');
  return [shelf('Trending songs',items)];
}

globalThis.plugin = {
  async init(context) {
    host = context;
    routingIp = catalogRoutingIp();
    host.home(discover);
    host.search('jiosaavn.search', async request => {
      const query = String(request.query ?? '').trim();
      if (!query || /^isrc:/i.test(query)) return {tracks:[]};
      const regionalCatalog = await host.settings.get('regionalCatalog');
      const limit = Math.max(1,Math.min(request.limit ?? 30,30));
      const params = {q:query,n:String(limit),p:'1'};
      const responses = await Promise.allSettled([
        api('search.getResults', params, {regionalCatalog}),
        api('search.getAlbumResults', params, {regionalCatalog}),
        api('search.getArtistResults', params, {regionalCatalog}),
        api('search.getPlaylistResults', params, {regionalCatalog})
      ]);
      rememberSongs(responses[0].value?.results, regionalCatalog);
      const groups = [['songs','song','tracks','track'],['albums','album','albums','album'],
        ['artists','artist','artists','artist'],['playlists','playlist','playlists','playlist']];
      const items = groups.map(([,type],i) => itemsFor(responses[i].value?.results,type));
      let quick;
      if (!items[0].length || responses.every(result => result.status === 'rejected')) {
        try {
          quick = await api('autocomplete.get',{query},{regionalCatalog,version:null});
          rememberSongs(quick?.songs?.data, regionalCatalog);
        }
        catch (error) { if (responses.every(result => result.status === 'rejected')) throw error; }
      }
      return Object.fromEntries(groups.map(([section,type,key,kind],i) =>
        [key,(items[i].length ? items[i] : itemsFor(quick?.[section]?.data,type)).slice(0,limit).map(item => item[kind])]));
    });
    host.metadataSource('jiosaavn.metadata', async request => {
      const value = parseSong(await song(request.identity));
      if (!value) return null;
      const {id,extras,...fields} = value;
      return {identity:{...request.identity,identifiers:{...request.identity.identifiers,jiosaavn:extras.jiosaavn}},fields,confidence:1};
    });
    host.catalog('jiosaavn.catalog', {
      album: async id => {
        const regionalCatalog = await host.settings.get('regionalCatalog');
        const data = await api('content.getAlbumDetails',{albumid:id},{regionalCatalog});
        rememberSongs(Array.isArray(data?.songs) ? data.songs : data?.list, regionalCatalog);
        return parseAlbum(data,id);
      },
      artist: async id => {
        const regionalCatalog = await host.settings.get('regionalCatalog');
        const data = await api('artist.getArtistPageDetails',{artistId:id,n_song:'25',n_album:'20'},{regionalCatalog});
        rememberSongs(Array.isArray(data?.topSongs) ? data.topSongs : data?.topSongs?.songs, regionalCatalog);
        return parseArtist(data,id);
      },
      playlist: async id => {
        const regionalCatalog = await host.settings.get('regionalCatalog');
        const data = await api('playlist.getDetails',{listid:id},{regionalCatalog});
        rememberSongs(Array.isArray(data?.songs) ? data.songs : data?.list, regionalCatalog);
        return parsePlaylist(data,id);
      }
    });
    host.audioSource('jiosaavn.audio',{transports:['DIRECT'],requirements:['audio:track-metadata']},async request => {
      const previews = await host.settings.get('previewEnabled');
      if (catalogId(request.identity)) return resolveSongStream(await song(request.identity),request.quality,previews);
      const trackMeta = request.configuration?.track;
      if (!trackMeta) return {error:{code:'IDENTITY_REQUIRED'}};
      const matched = await matchSong(trackMeta);
      if (!matched) return {error:{code:'NO_MATCH'}};
      return resolveSongStream(matched,request.quality,previews);
    });
  },
  dispose() { cache.clear(); matchCache.clear(); host = null; routingIp = null; }
};
