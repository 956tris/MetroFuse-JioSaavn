/* Metrolist Project (C) 2026, GPL-3.0. See SOURCE. */
import {parseSong,previewStream} from './catalog.js';

// DES permutations are the public FIPS 46-3 tables; this module only decodes
// the provider's catalog locator, never media content or DRM keys.
const IP = [58,50,42,34,26,18,10,2,60,52,44,36,28,20,12,4,62,54,46,38,30,22,14,6,64,56,48,40,32,24,16,8,57,49,41,33,25,17,9,1,59,51,43,35,27,19,11,3,61,53,45,37,29,21,13,5,63,55,47,39,31,23,15,7];
const FP = [40,8,48,16,56,24,64,32,39,7,47,15,55,23,63,31,38,6,46,14,54,22,62,30,37,5,45,13,53,21,61,29,36,4,44,12,52,20,60,28,35,3,43,11,51,19,59,27,34,2,42,10,50,18,58,26,33,1,41,9,49,17,57,25];
const PC1 = [57,49,41,33,25,17,9,1,58,50,42,34,26,18,10,2,59,51,43,35,27,19,11,3,60,52,44,36,63,55,47,39,31,23,15,7,62,54,46,38,30,22,14,6,61,53,45,37,29,21,13,5,28,20,12,4];
const PC2 = [14,17,11,24,1,5,3,28,15,6,21,10,23,19,12,4,26,8,16,7,27,20,13,2,41,52,31,37,47,55,30,40,51,45,33,48,44,49,39,56,34,53,46,42,50,36,29,32];
const P = [16,7,20,21,29,12,28,17,1,15,23,26,5,18,31,10,2,8,24,14,32,27,3,9,19,13,30,6,22,11,4,25];
const S = [
  [14,4,13,1,2,15,11,8,3,10,6,12,5,9,0,7,0,15,7,4,14,2,13,1,10,6,12,11,9,5,3,8,4,1,14,8,13,6,2,11,15,12,9,7,3,10,5,0,15,12,8,2,4,9,1,7,5,11,3,14,10,0,6,13],
  [15,1,8,14,6,11,3,4,9,7,2,13,12,0,5,10,3,13,4,7,15,2,8,14,12,0,1,10,6,9,11,5,0,14,7,11,10,4,13,1,5,8,12,6,9,3,2,15,13,8,10,1,3,15,4,2,11,6,7,12,0,5,14,9],
  [10,0,9,14,6,3,15,5,1,13,12,7,11,4,2,8,13,7,0,9,3,4,6,10,2,8,5,14,12,11,15,1,13,6,4,9,8,15,3,0,11,1,2,12,5,10,14,7,1,10,13,0,6,9,8,7,4,15,14,3,11,5,2,12],
  [7,13,14,3,0,6,9,10,1,2,8,5,11,12,4,15,13,8,11,5,6,15,0,3,4,7,2,12,1,10,14,9,10,6,9,0,12,11,7,13,15,1,3,14,5,2,8,4,3,15,0,6,10,1,13,8,9,4,5,11,12,7,2,14],
  [2,12,4,1,7,10,11,6,8,5,3,15,13,0,14,9,14,11,2,12,4,7,13,1,5,0,15,10,3,9,8,6,4,2,1,11,10,13,7,8,15,9,12,5,6,3,0,14,11,8,12,7,1,14,2,13,6,15,0,9,10,4,5,3],
  [12,1,10,15,9,2,6,8,0,13,3,4,14,7,5,11,10,15,4,2,7,12,9,5,6,1,13,14,0,11,3,8,9,14,15,5,2,8,12,3,7,0,4,10,1,13,11,6,4,3,2,12,9,5,15,10,11,14,1,7,6,0,8,13],
  [4,11,2,14,15,0,8,13,3,12,9,7,5,10,6,1,13,0,11,7,4,9,1,10,14,3,5,12,2,15,8,6,1,4,11,13,12,3,7,14,10,15,6,8,0,5,9,2,6,11,13,8,1,4,10,7,9,5,0,15,14,2,3,12],
  [13,2,8,4,6,15,11,1,10,9,3,14,5,0,12,7,1,15,13,8,10,3,7,4,12,5,6,11,0,14,9,2,7,11,4,1,9,12,14,2,0,6,10,13,15,3,5,8,2,1,14,7,4,10,8,13,15,12,9,0,3,5,6,11]
];
const permute = (bits, table) => table.map(position => bits[position - 1]);
const byteBits = bytes => bytes.flatMap(byte => Array.from({length:8},(_,index) => (byte >>> (7-index)) & 1));
// Fuse each S-box with its contribution to permutation P. The round then
// expands the right word in six-bit groups without allocating bit arrays.
const roundTables = S.map((box, index) => Int32Array.from({length:64}, (_, six) => {
  const row = ((six & 32) >>> 4) | (six & 1);
  const column = (six >>> 1) & 15;
  const nibble = box[row * 16 + column] << (28 - index * 4);
  return P.reduce((word, bit) => (word << 1) | ((nibble >>> (32 - bit)) & 1), 0);
}));
const keyBits = permute(byteBits(Array.from('38346591',character => character.charCodeAt(0))),PC1);
const keys = [];
let leftKey = keyBits.slice(0,28), rightKey = keyBits.slice(28);
for (const shift of [1,1,2,2,2,2,2,2,1,2,2,2,2,2,2,1]) {
  leftKey = leftKey.slice(shift).concat(leftKey.slice(0,shift));
  rightKey = rightKey.slice(shift).concat(rightKey.slice(0,shift));
  const bits = permute(leftKey.concat(rightKey),PC2);
  keys.unshift(roundTables.map((_, box) => bits.slice(box * 6, box * 6 + 6).reduce((word, bit) => (word << 1) | bit, 0)));
}

function decodeBase64(value) {
  if (typeof value !== 'string') return null;
  const text = value.replace(/\s/g,'');
  if (!text.length || text.length > 4096 || text.length % 4 || !/^[A-Za-z0-9+/]+={0,2}$/.test(text)) return null;
  const alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
  const bytes = [];
  for (let offset = 0; offset < text.length; offset += 4) {
    const digits = Array.from(text.slice(offset,offset+4),character => character === '=' ? 0 : alphabet.indexOf(character));
    const word = (digits[0]<<18) | (digits[1]<<12) | (digits[2]<<6) | digits[3];
    bytes.push((word>>>16)&255);
    if (text[offset+2] !== '=') bytes.push((word>>>8)&255);
    if (text[offset+3] !== '=') bytes.push(word&255);
  }
  return bytes.length % 8 === 0 ? bytes : null;
}

function permutedWord(bytes, offset, positions, start) {
  let word = 0;
  for (let index = start; index < start + 32; index++) {
    const bit = positions[index] - 1;
    word = (word << 1) | ((bytes[offset + (bit >>> 3)] >>> (7 - (bit & 7))) & 1);
  }
  return word;
}

export function decryptMediaUrl(encrypted) {
  const input = decodeBase64(encrypted);
  if (!input) return null;
  const output = new Uint8Array(input.length);
  const block = new Uint8Array(8);
  for (let offset = 0; offset < input.length; offset += 8) {
    let left = permutedWord(input, offset, IP, 0);
    let right = permutedWord(input, offset, IP, 32);
    for (const key of keys) {
      let expanded = (right >>> 1) | (right << 31);
      let next = left;
      for (let box = 0; box < 8; box++) {
        next ^= roundTables[box][(expanded >>> 26) ^ key[box]];
        expanded = (expanded << 4) | (expanded >>> 28);
      }
      left = right;
      right = next;
    }
    for (let index = 0; index < 4; index++) {
      const shift = 24 - index * 8;
      block[index] = right >>> shift;
      block[index + 4] = left >>> shift;
    }
    for (let half = 0; half < 8; half += 4) {
      const plain = permutedWord(block, 0, FP, half * 8);
      for (let index = 0; index < 4; index++) output[offset + half + index] = plain >>> (24 - index * 8);
    }
  }
  const padding = output[output.length-1];
  if (padding < 1 || padding > 8 || !output.slice(-padding).every(byte => byte === padding)) return null;
  const bytes = output.subarray(0,-padding);
  if (!bytes.every(byte => byte >= 32 && byte < 127)) return null;
  const url = String.fromCharCode(...bytes).trim().replace(/^http:\/\//i,'https://');
  return /^https:\/\/(?:[A-Za-z0-9-]+\.)*saavncdn\.com\/[A-Za-z0-9_./%?=&+~-]+$/i.test(url) ? url : null;
}

export function fullSongStream(song, quality = {}) {
  const track = parseSong(song);
  if (!track) return {error:{code:'TRACK_UNAVAILABLE'}};
  if (quality.lossless) return {error:{code:'LOSSLESS_UNAVAILABLE'}};
  const more = song.more_info ?? {};
  const encrypted = song.encrypted_media_url ?? more.encrypted_media_url;
  if (!encrypted) return {error:{code:'STREAM_UNAVAILABLE'}};
  const base = decryptMediaUrl(encrypted);
  if (!base) return {error:{code:'STREAM_DECODE_FAILED'}};
  const marker = /_(12|48|96|160|320)\.(mp3|mp4)(?=$|[?])/i;
  const match = base.match(marker);
  if (!match) return {error:{code:'STREAM_FORMAT_UNAVAILABLE'}};
  const has320 = String(song['320kbps'] ?? more['320kbps']).toLowerCase() === 'true';
  const preferred = quality.preset === 'LOW' ? 96000 : 320000;
  const ceiling = quality.maxBitrate == null ? preferred : Math.min(preferred,quality.maxBitrate);
  const bitrate = [320000,160000,96000,48000,12000].find(value => value <= ceiling && (value !== 320000 || has320));
  if (!bitrate) return {error:{code:'QUALITY_UNAVAILABLE'}};
  const locator = base.replace(marker,'_'+(bitrate/1000)+'.'+match[2].toLowerCase());
  const mp3 = match[2].toLowerCase() === 'mp3';
  return {stream:{transport:'DIRECT',locator,mimeType:mp3?'audio/mpeg':'audio/mp4',codec:mp3?'mp3':'mp4a.40.2',bitrate,
    ...(track.duration > 0 && {durationSeconds:Math.floor(track.duration/1000)}),
    attributes:{provider:'jiosaavn',content:'full song',trackId:track.id,resolvedMediaId:track.id}}};
}

export async function resolveSongStream(song, quality = {}, previews) {
  const full = fullSongStream(song,quality);
  if (full.stream || quality.lossless || full.error?.code === 'QUALITY_UNAVAILABLE' || !song?.more_info?.vlink) return full;
  const preview = previewStream(song,await previews());
  return preview.stream ? {stream:{...preview.stream,attributes:{...preview.stream.attributes,resolvedMediaId:preview.stream.attributes.trackId}}} : full;
}

const NOISE_RE = /(?:\s*[-–—|]\s*|\s+)(?:official(?:\s+music)?\s+(?:audio|video)|lyric(?:s)?(?:\s+video)?|visuali[sz]er|(?:\d{4}\s+)?remaster(?:ed)?(?:\s+\d{4})?)\s*$/i;
const FEAT_RE = /\b(?:feat\.?|ft\.?|featuring)\s+.*$/i;
const RECORDING_VER_RE = /\b(live|remix|acoustic|instrumental|karaoke|cover|demo|mashup|radio\s+edit)\b/gi;
const HAS_RECORDING_VER_RE = new RegExp(RECORDING_VER_RE.source, 'i');
const SPEED_VER_RE = /\b(sped\s*up|speed\s*up|slowed|nightcore)\b/i;

function normalizeText(value) {
  return String(value ?? '').normalize('NFD').replace(/[\u0300-\u036f]/g, '').toLowerCase()
    .replace(/[^\p{L}\p{N}]+/gu, ' ').trim().replace(/\s+/g, ' ');
}

function cleanTitleText(value) {
  return String(value ?? '')
    .replace(/\(([^)]*)\)|\[([^]]*)]/g, (full, a, b) => {
      const inner = a || b || '';
      return (NOISE_RE.test(' ' + inner) || HAS_RECORDING_VER_RE.test(inner) || FEAT_RE.test(inner) || SPEED_VER_RE.test(inner)) ? ' ' : full;
    })
    .replace(NOISE_RE, ' ').replace(FEAT_RE, ' ').replace(/\s+/g, ' ').trim();
}

function versionsOf(title) {
  const matches = [];
  for (const m of String(title ?? '').matchAll(/\(([^)]*)\)|\[([^]]*)]/g)) {
    for (const v of (m[0].match(RECORDING_VER_RE) ?? [])) matches.push(normalizeText(v));
  }
  return new Set(matches);
}

export function trackSearchQueries(meta) {
  const title = cleanTitleText(meta?.title) || String(meta?.title ?? '').trim();
  const primaryArtist = String(meta?.artist ?? '').split(/\s*(?:,|&|\b(?:feat\.?|ft\.?|featuring|and)\b)\s*/i)[0]?.trim() ?? '';
  const first = [title, primaryArtist].filter(Boolean).join(' ');
  const second = [String(meta?.title ?? '').trim(), String(meta?.artist ?? '').trim()].filter(Boolean).join(' ');
  return [...new Set([first, second].filter(Boolean))].filter((q, i, arr) => arr.findIndex(x => x.toLowerCase() === q.toLowerCase()) === i).slice(0, 2);
}

export function matchSongCandidate(meta, candidates) {
  const wantedTitle = normalizeText(cleanTitleText(meta?.title));
  if (!wantedTitle) return null;
  const wantedArtistTokens = new Set(normalizeText(meta?.artist).replace(/\b(?:feat|ft|featuring|and)\b/g, ' ').split(' ').filter(Boolean));
  const wantedDuration = Number(meta?.durationMillis ?? 0);
  const wantedTokens = new Set(wantedTitle.split(' '));
  const wantedVersions = versionsOf(meta?.title);
  const versionedSource = SPEED_VER_RE.test(String(meta?.title ?? ''));
  let best = null, bestScore = -1;
  for (const raw of (candidates ?? [])) {
    const song = parseSong(raw);
    if (!song) continue;
    const candTitle = normalizeText(cleanTitleText(song.title));
    if (!candTitle) continue;
    const exactTitle = wantedTitle === candTitle;
    const candTokens = new Set(candTitle.split(' ').filter(Boolean));
    const titleCov = [...candTokens].filter(t => wantedTokens.has(t)).length / Math.max(1, candTokens.size);
    const revTitleCov = [...wantedTokens].filter(t => candTokens.has(t)).length / Math.max(1, wantedTokens.size);
    const candArtistTokens = new Set(normalizeText(song.artist).replace(/\b(?:feat|ft|featuring|and)\b/g, ' ').split(' ').filter(Boolean));
    const artistCov = candArtistTokens.size ? [...candArtistTokens].filter(t => wantedArtistTokens.has(t)).length / candArtistTokens.size : 0;
    const revArtistCov = wantedArtistTokens.size ? [...wantedArtistTokens].filter(t => candArtistTokens.has(t)).length / wantedArtistTokens.size : 0;
    const artistMatches = artistCov >= 0.8 || revArtistCov >= 0.8;
    if (wantedArtistTokens.size > 0 && !artistMatches) continue;
    if (!exactTitle && !(titleCov >= 0.8 && revTitleCov >= 0.8 && artistMatches)) continue;
    const candVersions = versionsOf(song.title);
    if (wantedVersions.size !== candVersions.size || [...wantedVersions].some(v => !candVersions.has(v))) continue;
    if (!versionedSource && SPEED_VER_RE.test(song.title)) continue;
    if (wantedDuration > 0 && song.duration > 0 && !versionedSource) {
      const diff = Math.abs(wantedDuration - song.duration);
      if (diff > 45000 || (diff > 12000 && diff / wantedDuration > 0.25)) continue;
    }
    const base = exactTitle ? (artistMatches ? 400 : 350) : ((wantedTitle.includes(candTitle) || candTitle.includes(wantedTitle)) ? 300 : 200);
    const durScore = wantedDuration > 0 && song.duration > 0 ? 30 - Math.min(30, Math.floor(Math.abs(wantedDuration - song.duration) / 1000)) : 0;
    const playable = (raw.encrypted_media_url ?? raw.more_info?.encrypted_media_url) ? 50 : 0;
    const score = base + durScore + playable;
    if (score > bestScore) { bestScore = score; best = raw; }
  }
  return best;
}
