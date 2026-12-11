(() => {
  'use strict';
  const bridge = window.AnythingMediaCapture;
  if (!bridge || typeof bridge.postMessage !== 'function') return;
  const installed = Symbol.for('anything.media.capture.installed');
  if (window[installed]) return;
  window[installed] = true;
  const limit = 384 * 1024;
  const xhrRequests = new WeakMap();
  const waiting = [];
  let documentToken;
  let activeVideo;
  let activeSource;
  let lastPlayback;
  const resourceHints = new Set();
  const mp4Responses = new Set();
  const mediaSourceTimes = new Map();
  const createMediaURL = URL.createObjectURL;
  if (typeof createMediaURL === 'function' && typeof MediaSource === 'function') {
    URL.createObjectURL = function (object) {
      const url = Reflect.apply(createMediaURL, this, arguments);
      if (object instanceof MediaSource) {
        if (mediaSourceTimes.size >= 32) mediaSourceTimes.delete(mediaSourceTimes.keys().next().value);
        mediaSourceTimes.set(url, performance.now());
      }
      return url;
    };
  }
  function nearbyPlaylist(video) {
    const created = mediaSourceTimes.get(video.currentSrc);
    if (created === undefined) return '';
    const candidates = new Set();
    for (const entry of performance.getEntriesByType('resource').slice(-256)) {
      if (Math.abs(entry.startTime - created) > 5000) continue;
      const address = asUrl(entry.name);
      if (address && typeOf(address, entry.contentType) === 'hls') candidates.add(address.href);
    }
    return candidates.size === 1 ? candidates.values().next().value : '';
  }

  function sendRecord(record) {
    try {
      if (documentToken) bridge.postMessage(JSON.stringify({ ...record, documentToken }));
      else if (waiting.length < 24) waiting.push(record);
    } catch (_) {
      // The page still plays if the app has closed this frame's channel.
    }
  }

  bridge.onmessage = event => {
    if (!documentToken && typeof event.data === 'string' && event.data.length === 36) {
      documentToken = event.data;
      for (const record of waiting.splice(0)) sendRecord(record);
    }
  };
  bridge.postMessage('ready');

  // Keep a few small File/Blob objects available if a page revokes its download URL after a click.
  // MediaSource objects used by streaming players never enter this table.
  if (window === window.top) {
    const maxBlobBytes = 16 * 1024 * 1024;
    const maxChunk = 128 * 1024;
    const blobs = new Map();
    const createObjectURL = URL.createObjectURL;
    const revokeObjectURL = URL.revokeObjectURL;
    const originalFetch = window.fetch;
    let workerRead;
    function rememberBlob(url, object) {
      if (object instanceof Blob && object.size <= maxBlobBytes) {
        for (const [key, item] of blobs) if (Date.now() >= item.expires) blobs.delete(key);
        if (blobs.size === 3) blobs.delete(blobs.keys().next().value);
        blobs.set(url, { object, expires: Date.now() + 120000 });
      }
    }
    URL.createObjectURL = function (object) {
      const url = Reflect.apply(createObjectURL, this, arguments);
      rememberBlob(url, object);
      return url;
    };
    function storePageFile(object) {
      const blobUrl = Reflect.apply(createObjectURL, URL, [object]);
      rememberBlob(blobUrl, object);
      Reflect.apply(revokeObjectURL, URL, [blobUrl]);
      return blobUrl;
    }
    function inlineBlob(address) {
      const comma = address.indexOf(',');
      if (comma < 5 || comma > 256) throw new Error();
      const meta = address.slice(5, comma).split(';');
      const encoded = new TextEncoder().encode(address.slice(comma + 1).split('#', 1)[0]);
      let written = 0;
      for (let i = 0; i < encoded.length; i++) {
        if (encoded[i] !== 37) {
          encoded[written++] = encoded[i];
          continue;
        }
        const digits = String.fromCharCode(encoded[i + 1], encoded[i + 2]);
        if (!/^[a-f0-9]{2}$/i.test(digits)) throw new Error();
        encoded[written++] = parseInt(digits, 16);
        i += 2;
      }
      let bytes = encoded.subarray(0, written);
      if (meta.length > 1 && meta[meta.length - 1].toLowerCase() === 'base64') {
        if (written > Math.ceil(maxBlobBytes / 3) * 4) throw new Error();
        const decoded = atob(new TextDecoder('utf-8', { fatal: true }).decode(bytes));
        bytes = Uint8Array.from(decoded, value => value.charCodeAt(0));
      }
      if (bytes.byteLength > maxBlobBytes) throw new Error();
      return new Blob([bytes], { type: meta[0] || 'text/plain' });
    }
    document.addEventListener('click', event => {
      if (!event.isTrusted || event.defaultPrevented) return;
      const anchor = event.composedPath().find(node => node instanceof HTMLAnchorElement);
      if (!anchor?.hasAttribute('download')) return;
      if (!anchor.href.startsWith('data:')) {
        const url = asUrl(anchor.href);
        if (navigator.serviceWorker?.controller && url?.origin === location.origin) {
          event.preventDefault();
          sendRecord({ workerLink: url.href, name: anchor.download.slice(0, 256) });
        }
        return;
      }
      event.preventDefault();
      const inline = anchor.href;
      if (inline.length > 3 * maxBlobBytes + 256) {
        sendRecord({ inlineFile: true });
        return;
      }
      try {
        const object = inlineBlob(inline);
        sendRecord({ inlineFile: true, blobUrl: storePageFile(object), size: object.size,
          mime: object.type.split(';', 1)[0].trim(), name: anchor.download.slice(0, 256) });
      } catch (_) {
        sendRecord({ inlineFile: true });
      }
    });
    Object.defineProperty(window, Symbol.for('anything.blob.download'), {
      value(url, job, offset, count) {
        const item = blobs.get(url);
        const blob = item && Date.now() < item.expires ? item.object : null;
        if (!job) return blob ? [blob.size, blob.type, blob instanceof File ? blob.name : ''] : null;
        if (!blob || !Number.isSafeInteger(offset) || !Number.isSafeInteger(count)
            || offset < 0 || count < 1 || count > maxChunk || offset + count > blob.size) return false;
        void blob.slice(offset, offset + count).arrayBuffer().then(buffer => {
          const bytes = new Uint8Array(buffer);
          let data = '';
          for (let begin = 0; begin < bytes.length; begin += 8192) {
            data += String.fromCharCode(...bytes.subarray(begin, begin + 8192));
          }
          sendRecord({ blobJob: job, blobOffset: offset, blobData: btoa(data) });
        }).catch(() => sendRecord({ blobJob: job, blobOffset: offset }));
        return true;
      }
    });
    Object.defineProperty(window, Symbol.for('anything.worker.download'), {
      value(address, job, requireAttachment) {
        if (workerRead || !requireAttachment && !navigator.serviceWorker?.controller) return false;
        const url = asUrl(address);
        if (!url || url.origin !== location.origin || url.href !== address) return false;
        const controller = new AbortController();
        workerRead = { job, controller };
        void (async () => {
          const response = await Reflect.apply(originalFetch, window, [address, {
            credentials: 'same-origin', mode: 'same-origin', redirect: 'error', signal: controller.signal
          }]);
          const mime = response.headers.get('content-type') || '';
          const attachment = /^\s*attachment\s*(?:;|$)/i.test(response.headers.get('content-disposition') || '');
          if (response.status !== 200 || response.url && response.url !== address || !response.body
              || Number(response.headers.get('content-length')) > maxBlobBytes
              || !attachment && (requireAttachment || /^\s*text\/html\s*(?:;|$)/i.test(mime))) {
            void response.body?.cancel().catch(() => {});
            throw new Error();
          }
          const reader = response.body.getReader();
          const parts = [];
          let size = 0;
          try {
            for (;;) {
              const { done, value } = await reader.read();
              if (done) break;
              size += value.byteLength;
              if (size > maxBlobBytes) throw new Error();
              parts.push(value);
            }
          } finally {
            void reader.cancel().catch(() => {});
          }
          const object = new Blob(parts, { type: mime.split(';', 1)[0].trim() });
          sendRecord({ workerFile: job, blobUrl: storePageFile(object), size, mime: object.type });
        })().catch(() => sendRecord({ workerFile: job })).finally(() => {
          if (workerRead?.job === job) workerRead = null;
        });
        return true;
      }
    });
    Object.defineProperty(window, Symbol.for('anything.worker.abort'), {
      value(job) {
        if (workerRead?.job === job) {
          workerRead.controller.abort();
          workerRead = null;
        }
      }
    });
    addEventListener('pagehide', () => {
      workerRead?.controller.abort();
      blobs.clear();
    });
  }

  function observePlayback(video) {
    if (!(video instanceof HTMLMediaElement) || video.ended || video.readyState < 1
        || video instanceof HTMLVideoElement && !video.videoWidth) return;
    const sourceChanged = activeVideo !== video || activeSource !== video.currentSrc;
    if (sourceChanged) {
      activeVideo = video;
      activeSource = video.currentSrc;
      resourceHints.clear();
    }
    let source;
    if (activeSource) {
      const parsed = new URL(activeSource, document.baseURI);
      parsed.hash = '';
      source = asUrl(parsed.href);
    }
    const canSave = !video.mediaKeys && !video.srcObject
      && (video.crossOrigin || '').toLowerCase() !== 'use-credentials'
      && !video.controlsList?.contains('nodownload');
    const mp4Response = !!source && mp4Responses.has(source.href);
    const type = source && typeOf(source, '');
    const directUrl = source && canSave && !type ? source.href : '';
    const audio = video instanceof HTMLAudioElement;
    const height = audio ? 0 : video.videoHeight;
    const seconds = Number.isFinite(video.duration) ? Math.round(video.duration) : 0;
    const blobPlaylist = canSave && !video.paused && mediaSourceTimes.has(activeSource)
      ? nearbyPlaylist(video) : '';
    const key = `${directUrl}|${height}|${seconds}|${mp4Response}|${video.paused}|${blobPlaylist}`;
    if (sourceChanged || lastPlayback !== key) {
      lastPlayback = key;
      sendRecord({ playing: true, directUrl, mp4Response, audio, videoHeight: height, seconds, blobPlaylist });
    }
    if (sourceChanged && canSave && (activeSource.startsWith('blob:') || source && /\.m3u8$/i.test(source.pathname))) {
      for (const entry of performance.getEntriesByType('resource').slice(-256)) observeResource(entry);
    }
  }

  function watchPlayback(root) {
    for (const type of ['loadedmetadata', 'durationchange', 'playing', 'timeupdate', 'resize']) {
      root.addEventListener(type, event => {
        if (event.isTrusted) observePlayback(event.target);
      }, true);
    }
  }

  watchPlayback(document);
  const attachShadow = Element.prototype.attachShadow;
  if (typeof attachShadow === 'function') {
    Element.prototype.attachShadow = function (options) {
      const root = Reflect.apply(attachShadow, this, arguments);
      if (root.mode === 'open') watchPlayback(root);
      return root;
    };
  }

  function asUrl(value) {
    try {
      const parsed = new URL(String(value), document.baseURI);
      return parsed.protocol === 'https:' && !parsed.username && !parsed.password && !parsed.hash ? parsed : null;
    } catch (_) {
      return null;
    }
  }

  function observeMp4(address, mime) {
    if (!/^(?:video|application)\/mp4\s*(?:;|$)/i.test(mime || '')) return;
    if (mp4Responses.size === 32) mp4Responses.delete(mp4Responses.values().next().value);
    mp4Responses.add(address.href);
    if (activeSource === address.href) observePlayback(activeVideo);
  }

  function observeResource(entry) {
    const address = asUrl(entry.name);
    if (address) observeMp4(address, entry.contentType);
    hintPlaylist(entry);
  }

  function typeOf(address, mime) {
    const path = address.pathname.toLowerCase();
    const type = String(mime || '').split(';', 1)[0].trim().toLowerCase();
    if (path.endsWith('.vtt') || type === 'text/vtt') return 'subtitle';
    if (type === 'application/dash+xml') return 'dash';
    if (path.endsWith('.m3u8') || /^(?:application|audio|video)\/(?:vnd\.apple\.|x-)?mpegurl$/.test(type)) {
      return 'hls';
    }
    return '';
  }

  function hintPlaylist(entry) {
    if (resourceHints.size >= 6 || !activeVideo || activeVideo.paused || activeVideo.mediaKeys
        || activeVideo.srcObject || activeVideo.controlsList?.contains('nodownload')
        || (activeVideo.crossOrigin || '').toLowerCase() === 'use-credentials') return;
    const address = asUrl(entry.name);
    const playingStream = activeSource?.startsWith('blob:') || activeSource === address?.href;
    if (!address || !playingStream || typeOf(address, entry.contentType) !== 'hls'
        || resourceHints.has(address.href)) return;
    resourceHints.add(address.href);
    sendRecord({ playlistHint: address.href });
  }

  if (typeof PerformanceObserver === 'function') {
    try {
      new PerformanceObserver(list => {
        for (const entry of list.getEntries()) observeResource(entry);
      }).observe({ type: 'resource' });
    } catch (_) {
      // Some WebView versions only provide the resource timing snapshot.
    }
  }

  function report(request, finalUrl, status, mime, text) {
    if (!request || !finalUrl || status !== 200) return;
    sendRecord({
      requestUrl: request.href,
      responseUrl: finalUrl.href,
      status,
      mime,
      text
    });
  }

  function mayBeMislabeledPlaylist(mime) {
    return /^(?:image\/(?:jpeg|png)|text\/plain|application\/octet-stream)\s*(?:;|$)/i.test(mime);
  }

  function startsPlaylist(text) {
    return text.startsWith('#EXTM3U\n') || text.startsWith('#EXTM3U\r\n');
  }

  async function readPlaylist(response, sniff) {
    if (Number(response.headers.get('content-length')) > limit) return null;
    const clone = response.clone();
    if (!clone.body) return null;
    const reader = clone.body.getReader();
    const decoder = new TextDecoder('utf-8', { fatal: true });
    let bytes = 0;
    let text = '';
    try {
      for (;;) {
        const chunk = await reader.read();
        if (chunk.done) {
          text += decoder.decode();
          return !sniff || startsPlaylist(text) ? text : null;
        }
        bytes += chunk.value.byteLength;
        if (bytes > limit) return null;
        text += decoder.decode(chunk.value, { stream: true });
        if (sniff && text.length >= 9 && !startsPlaylist(text)) return null;
      }
    } finally {
      // A tee's cancellation can wait for the page's reader. Do not wait for it.
      void reader.cancel().catch(() => {});
    }
  }

  const fetch = window.fetch;
  if (typeof fetch === 'function') {
    window.fetch = function (input, options) {
      const promise = Reflect.apply(fetch, this, arguments);
      try {
        const request = asUrl(input && input.url ? input.url : input);
        const method = String((options && options.method) || (input && input.method) || 'GET');
        if (request && method.toUpperCase() === 'GET') {
          void promise.then(async response => {
            const finalUrl = response.url ? asUrl(response.url) : null;
            if (!finalUrl || response.type === 'opaque') return;
            const mime = response.headers.get('content-type') || '';
            if (response.status === 200 || response.status === 206) observeMp4(finalUrl, mime);
            if (response.status !== 200) return;
            const kind = typeOf(finalUrl, mime);
            if (kind === 'subtitle' || kind === 'dash') report(request, finalUrl, response.status, mime, null);
            if (kind === 'hls' || !kind && mayBeMislabeledPlaylist(mime)) {
              const text = await readPlaylist(response, kind !== 'hls');
              if (text !== null) report(request, finalUrl, response.status, mime, text);
            }
          }).catch(() => {});
        }
      } catch (_) {
        // Ignore telemetry failures and return the original promise.
      }
      return promise;
    };
  }

  if (typeof XMLHttpRequest === 'function') {
    const proto = XMLHttpRequest.prototype;
    const open = proto.open;
    const send = proto.send;
    proto.open = function (method, address) {
      const result = Reflect.apply(open, this, arguments);
      xhrRequests.set(this, String(method).toUpperCase() === 'GET' ? asUrl(address) : null);
      return result;
    };
    proto.send = function () {
      const request = xhrRequests.get(this);
      if (request) {
        this.addEventListener('loadend', async () => {
          try {
            const finalUrl = this.responseURL ? asUrl(this.responseURL) : null;
            if (!finalUrl) return;
            const mime = this.getResponseHeader('content-type') || '';
            if (this.status === 200 || this.status === 206) observeMp4(finalUrl, mime);
            if (this.status !== 200) return;
            const kind = typeOf(finalUrl, mime);
            if (kind === 'subtitle' || kind === 'dash') report(request, finalUrl, this.status, mime, null);
            const sniff = !kind && mayBeMislabeledPlaylist(mime);
            if (kind !== 'hls' && !sniff) return;
            let text;
            if (this.responseType === '' || this.responseType === 'text') {
              text = this.responseText;
              if (sniff && !startsPlaylist(text)) return;
              if (text.length > limit || new TextEncoder().encode(text).length > limit) return;
            } else if (this.responseType === 'arraybuffer' || this.responseType === 'blob') {
              const body = this.response;
              if (!body || (this.responseType === 'blob' ? body.size : body.byteLength) > limit) return;
              const bytes = this.responseType === 'blob' ? await body.arrayBuffer() : body;
              const decoder = new TextDecoder('utf-8', { fatal: true });
              if (sniff && !startsPlaylist(decoder.decode(bytes.slice(0, 9)))) return;
              text = decoder.decode(bytes);
            } else {
              return;
            }
            report(request, finalUrl, 200, mime, text);
          } catch (_) {
            // A failed observation stays invisible to the player.
          }
        }, { once: true });
      }
      return Reflect.apply(send, this, arguments);
    };
  }
})();
