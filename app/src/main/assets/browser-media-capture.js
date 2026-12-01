(() => {
  'use strict';
  const bridge = window.AnythingMediaCapture;
  if (!bridge || typeof bridge.postMessage !== 'function') return;
  const installed = Symbol.for('anything.media.capture.installed');
  if (window[installed]) return;
  window[installed] = true;
  const limit = 256 * 1024;
  const xhrRequests = new WeakMap();
  const waiting = [];
  let documentToken;
  let activeVideo;
  let activeSource;
  const resourceHints = new Set();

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

  for (const type of ['playing', 'timeupdate']) {
    document.addEventListener(type, event => {
      const video = event.target;
      if (!event.isTrusted || !(video instanceof HTMLVideoElement) || video.paused
          || video.ended || video.videoWidth === 0) return;
      if (activeVideo === video && activeSource === video.currentSrc) return;
      activeVideo = video;
      activeSource = video.currentSrc;
      const source = asUrl(activeSource);
      const canSave = !video.mediaKeys && !video.srcObject
        && (video.crossOrigin || '').toLowerCase() !== 'use-credentials'
        && !video.controlsList?.contains('nodownload');
      const seconds = Number.isFinite(video.duration) ? Math.round(video.duration) : 0;
      if (source && canSave && /\.mp4$/i.test(source.pathname)) {
        sendRecord({ playing: true, directUrl: source.href, videoHeight: video.videoHeight, seconds });
      } else {
        sendRecord({ playing: true, seconds });
      }
      if (canSave && (activeSource.startsWith('blob:') || source && /\.m3u8$/i.test(source.pathname))) {
        for (const entry of performance.getEntriesByType('resource').slice(-256)) hintPlaylist(entry);
      }
    }, true);
  }

  function asUrl(value) {
    try {
      const parsed = new URL(String(value), location.href);
      return parsed.protocol === 'https:' && !parsed.username && !parsed.password ? parsed : null;
    } catch (_) {
      return null;
    }
  }

  function typeOf(address, mime) {
    const path = address.pathname.toLowerCase();
    const type = String(mime || '').split(';', 1)[0].trim().toLowerCase();
    if (path.endsWith('.vtt') || type === 'text/vtt') return 'subtitle';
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
        for (const entry of list.getEntries()) hintPlaylist(entry);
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

  async function readPlaylist(response) {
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
        if (chunk.done) return text + decoder.decode();
        bytes += chunk.value.byteLength;
        if (bytes > limit) return null;
        text += decoder.decode(chunk.value, { stream: true });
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
            if (!finalUrl || response.status !== 200 || response.type === 'opaque') return;
            const mime = response.headers.get('content-type') || '';
            const kind = typeOf(finalUrl, mime);
            if (kind === 'subtitle') report(request, finalUrl, response.status, mime, null);
            if (kind === 'hls') {
              const text = await readPlaylist(response);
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
        this.addEventListener('loadend', () => {
          try {
            const finalUrl = this.responseURL ? asUrl(this.responseURL) : null;
            if (!finalUrl || this.status !== 200) return;
            const mime = this.getResponseHeader('content-type') || '';
            const kind = typeOf(finalUrl, mime);
            if (kind === 'subtitle') report(request, finalUrl, this.status, mime, null);
            if (kind !== 'hls') return;
            let text;
            if (this.responseType === '' || this.responseType === 'text') {
              text = this.responseText;
              if (text.length > limit || new TextEncoder().encode(text).length > limit) return;
            } else if (this.responseType === 'arraybuffer' && this.response && this.response.byteLength <= limit) {
              text = new TextDecoder('utf-8', { fatal: true }).decode(this.response);
            } else {
              return;
            }
            report(request, finalUrl, this.status, mime, text);
          } catch (_) {
            // A failed observation stays invisible to the player.
          }
        }, { once: true });
      }
      return Reflect.apply(send, this, arguments);
    };
  }
})();
