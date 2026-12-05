/* OrangeDrop receiver page. File names come from other devices, so they are only ever
   inserted with textContent (never innerHTML). */
(function () {
  'use strict';

  var OD = window.OD;
  var $ = function (id) { return document.getElementById(id); };

  var T = {
    connected: 'Połączono',
    offline: 'Brak połączenia',
    offlineBanner: 'Utracono połączenie z drugim urządzeniem. Sprawdź, czy jest włączone i w tej samej sieci Wi-Fi. Próbuję ponownie…',
    pinWrong: 'Nieprawidłowy kod. Sprawdź go na ekranie drugiego urządzenia.',
    pinLocked: function (s) { return 'Za dużo nieudanych prób. Spróbuj ponownie za ' + OD.formatEta(s) + '.'; },
    badLink: 'Ten link jest nieaktualny. Wpisz kod z ekranu drugiego urządzenia.',
    lockedLink: 'Za dużo nieudanych prób. Odczekaj chwilę i wpisz kod.',
    filesSub: function (n, total) { return n + ' ' + (n === 1 ? 'plik' : 'plików') + ' · ' + OD.formatBytes(total); },
    uploadSub: function (max) { return 'Limit pojedynczego pliku: ' + OD.formatBytes(max) + '.'; },
    download: 'Pobierz',
    cancel: 'Anuluj',
    queued: 'Oczekuje',
    done: 'Wysłano',
    cancelled: 'Anulowano',
    sending: 'Wysyłanie',
    receiving: 'Pobieranie',
    uploadingNow: 'Wysyłanie na to urządzenie',
    noConnection: 'Brak połączenia z urządzeniem.',
    summary: function (done, total) { return 'Wysłano ' + done + ' z ' + total; },
    askWaiting: 'Czekam, aż ktoś zatwierdzi na drugim urządzeniu…',
    askDenied: 'Drugie urządzenie odrzuciło prośbę.',
    askExpired: 'Nikt nie zatwierdził na czas. Spróbuj ponownie.',
    askLocked: 'Za dużo prób. Spróbuj ponownie za chwilę.'
  };

  var CSRF = { 'X-OrangeDrop': '1' };

  var state = null;
  var lastRevision = -1;
  var failures = 0;
  var pollTimer = null;
  var lockTimer = null;
  var lockedUntil = 0;
  var signedIn = false;

  /* ---------- tiny DOM helper ---------- */
  function el(tag, className, text) {
    var node = document.createElement(tag);
    if (className) node.className = className;
    if (text != null) node.textContent = text;
    return node;
  }

  function api(path, options) {
    options = options || {};
    var headers = Object.assign({}, CSRF, options.headers || {});
    return fetch(path, Object.assign({}, options, { credentials: 'same-origin', cache: 'no-store', headers: headers }));
  }

  /* ---------- screens & connection state ---------- */
  function showLocked(message, isError) {
    signedIn = false;
    $('screen-locked').hidden = false;
    $('screen-main').hidden = true;
    if (message) setPinMessage(message, isError);
  }

  function showMain() {
    signedIn = true;
    $('screen-locked').hidden = true;
    $('screen-main').hidden = false;
    setPinMessage('', false);
  }

  function setConn(ok) {
    var box = $('conn');
    box.hidden = false;
    box.classList.toggle('off', !ok);
    $('conn-text').textContent = ok ? T.connected : T.offline;
    var banner = $('banner');
    banner.hidden = ok;
    banner.textContent = ok ? '' : T.offlineBanner;
  }

  function setPinMessage(text, isError) {
    var node = $('pin-msg');
    node.hidden = !text;
    node.textContent = text || '';
    node.classList.toggle('error', !!isError);
  }

  /* ---------- polling ---------- */
  function schedule(ms) {
    clearTimeout(pollTimer);
    pollTimer = setTimeout(poll, ms);
  }

  function poll() {
    api('/api/state').then(function (res) {
      if (res.status === 401) {
        failures = 0;
        setConn(true);
        if (signedIn) showLocked(OD.errorMessage(401), true);
        else if ($('screen-locked').hidden) showLocked();
        schedule(4000);
        return null;
      }
      if (!res.ok) throw new Error('http ' + res.status);
      return res.json().then(function (data) {
        failures = 0;
        state = data;
        setConn(true);
        showMain();
        render();
        schedule(state.transfers.length > 0 || activeUploads() > 0 ? 1000 : 2500);
      });
    }).catch(function () {
      failures++;
      if (failures >= 2) setConn(false);
      schedule(Math.min(1000 * failures, 5000));
    });
  }

  /* ---------- render ---------- */
  function render() {
    var canDownload = !!state.canDownload;
    var canUpload = !!state.canUpload;
    $('card-download').hidden = !canDownload;
    $('card-upload').hidden = !canUpload;
    if (canUpload) $('upload-sub').textContent = T.uploadSub(state.maxUploadBytes);
    if (canDownload && state.revision !== lastRevision) {
      lastRevision = state.revision;
      renderFiles();
    }
    renderTransfers();
  }

  function renderFiles() {
    var list = $('files');
    list.textContent = '';
    var total = 0;
    state.files.forEach(function (file) {
      total += file.size;
      var row = el('li', 'row');
      row.appendChild(el('span', 'badge', OD.extensionBadge(file.name)));
      var info = el('div');
      info.appendChild(el('div', 'name', file.name));
      info.appendChild(el('div', 'meta', OD.formatBytes(file.size)));
      row.appendChild(info);
      var link = el('a', 'btn primary', T.download);
      link.href = '/api/files/' + encodeURIComponent(file.id);
      link.setAttribute('download', file.name);
      row.appendChild(link);
      list.appendChild(row);
    });
    var empty = state.files.length === 0;
    $('files-empty').hidden = !empty;
    $('download-all').hidden = empty;
    $('files-sub').textContent = empty ? '' : T.filesSub(state.files.length, total);
  }

  function renderTransfers() {
    var list = $('transfers');
    var mine = state.transfers.filter(function (t) { return t.direction === 'download'; });
    $('card-transfers').hidden = mine.length === 0;
    list.textContent = '';
    mine.forEach(function (t) {
      var row = el('li', 'row');
      row.appendChild(el('span', 'badge', OD.extensionBadge(t.name)));
      var info = el('div');
      info.appendChild(el('div', 'name', t.name));
      info.appendChild(el('div', 'meta', transferMeta(t.done, t.total, t.speed, t.eta)));
      row.appendChild(info);
      row.appendChild(el('span'));
      row.appendChild(progressBar(t.total ? t.done / t.total : 0));
      list.appendChild(row);
    });
  }

  function transferMeta(done, total, speed, eta) {
    var parts = [OD.formatBytes(done) + (total ? ' z ' + OD.formatBytes(total) : '')];
    if (speed > 0) parts.push(OD.formatSpeed(speed));
    if (eta != null) parts.push('zostało ' + OD.formatEta(eta));
    return parts.join(' · ');
  }

  function progressBar(fraction) {
    var wrap = el('div', 'progress');
    var bar = el('div', 'bar');
    var fill = document.createElement('i');
    fill.style.width = Math.max(0, Math.min(100, fraction * 100)) + '%';
    bar.appendChild(fill);
    wrap.appendChild(bar);
    return wrap;
  }

  /* ---------- sign-in ---------- */
  function submitPin() {
    var pin = OD.normalizePin($('pin').value);
    if (pin.length < 6 || Date.now() < lockedUntil) return;
    $('pin-submit').disabled = true;
    api('/api/pin', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ pin: pin })
    }).then(function (res) {
      if (res.ok) {
        $('pin').value = '';
        history.replaceState(null, '', location.pathname);
        poll();
        return;
      }
      return res.json().catch(function () { return {}; }).then(function (body) {
        if (res.status === 429) startLock(body.retryAfterSeconds || 60);
        else setPinMessage(T.pinWrong, true);
        $('pin').select();
      });
    }).catch(function () {
      setPinMessage(T.noConnection, true);
    }).then(function () {
      if (Date.now() >= lockedUntil) $('pin-submit').disabled = false;
    });
  }

  function startLock(seconds) {
    lockedUntil = Date.now() + seconds * 1000;
    $('pin-submit').disabled = true;
    $('pin').disabled = true;
    clearInterval(lockTimer);
    var tick = function () {
      var left = Math.ceil((lockedUntil - Date.now()) / 1000);
      if (left <= 0) {
        clearInterval(lockTimer);
        $('pin').disabled = false;
        $('pin-submit').disabled = false;
        setPinMessage('', false);
        $('pin').focus();
        return;
      }
      setPinMessage(T.pinLocked(left), true);
    };
    tick();
    lockTimer = setInterval(tick, 1000);
  }

  /* ---------- ask for access (no code) ---------- */
  var askTimer = null;
  var askId = null;

  function setAskMessage(text) {
    var node = $('ask-msg');
    node.hidden = !text;
    node.textContent = text || '';
  }

  function stopAsking() {
    clearTimeout(askTimer);
    askId = null;
    $('ask-access').disabled = false;
    $('ask-cancel').hidden = true;
  }

  function pollAsk(id) {
    if (askId !== id) return;
    api('/api/request/' + encodeURIComponent(id)).then(function (res) {
      if (askId !== id) return null;
      if (res.status === 404) { stopAsking(); setAskMessage(T.askExpired); return null; }
      return res.json().then(function (body) {
        if (askId !== id) return;
        if (body.status === 'approved') { stopAsking(); setAskMessage(''); poll(); }
        else if (body.status === 'denied') { stopAsking(); setAskMessage(T.askDenied); }
        else askTimer = setTimeout(function () { pollAsk(id); }, 1000);
      });
    }).catch(function () {
      if (askId === id) askTimer = setTimeout(function () { pollAsk(id); }, 2000);
    });
  }

  function askAccess() {
    $('ask-access').disabled = true;
    setAskMessage(T.askWaiting);
    api('/api/request', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: '{}' })
      .then(function (res) {
        if (res.status === 429) { stopAsking(); setAskMessage(T.askLocked); return null; }
        if (!res.ok) throw new Error('http ' + res.status);
        return res.json();
      })
      .then(function (body) {
        if (!body) return;
        askId = body.id;
        $('ask-cancel').hidden = false;
        pollAsk(body.id);
      })
      .catch(function () { stopAsking(); setAskMessage(T.noConnection); });
  }

  /* ---------- uploads ---------- */
  var uploads = [];
  var uploadSeq = 0;
  var pumping = false;
  var lastUploadRender = 0;

  function activeUploads() {
    return uploads.filter(function (u) { return u.status === 'queued' || u.status === 'uploading'; }).length;
  }

  function enqueue(entries) {
    entries.forEach(function (entry) {
      uploads.push({
        id: ++uploadSeq, file: entry.file, path: entry.path, status: 'queued',
        loaded: 0, speed: 0, message: '', xhr: null
      });
    });
    renderUploads(true);
    pump();
  }

  function pump() {
    if (pumping) return;
    var next = uploads.filter(function (u) { return u.status === 'queued'; })[0];
    if (!next) return;
    pumping = true;
    sendOne(next).then(function () {
      pumping = false;
      pump();
    });
  }

  function sendOne(item) {
    return new Promise(function (resolve) {
      var meter = new OD.SpeedMeter();
      var xhr = new XMLHttpRequest();
      item.xhr = xhr;
      item.status = 'uploading';
      meter.update(0, Date.now());
      xhr.open('POST', OD.uploadUrl(item.path));
      xhr.setRequestHeader('X-OrangeDrop', '1');
      xhr.setRequestHeader('Content-Type', 'application/octet-stream');
      xhr.upload.onprogress = function (e) {
        item.loaded = e.loaded;
        item.speed = meter.update(e.loaded, Date.now());
        renderUploads(false);
      };
      xhr.onload = function () {
        if (xhr.status === 201) {
          item.status = 'done';
          item.loaded = item.file.size;
        } else {
          var code = null;
          try { code = JSON.parse(xhr.responseText).error; } catch (e) { /* not JSON */ }
          item.status = 'error';
          item.message = OD.errorMessage(xhr.status, code);
          if (xhr.status === 401) showLocked(OD.errorMessage(401), true);
        }
        finish();
      };
      xhr.onerror = function () { item.status = 'error'; item.message = T.noConnection; finish(); };
      xhr.onabort = function () { item.status = 'cancelled'; finish(); };
      function finish() { item.xhr = null; renderUploads(true); resolve(); }
      xhr.send(item.file);
      renderUploads(true);
    });
  }

  function cancelUpload(item) {
    if (item.status === 'queued') { item.status = 'cancelled'; renderUploads(true); }
    else if (item.status === 'uploading' && item.xhr) item.xhr.abort();
  }

  function renderUploads(force) {
    var now = Date.now();
    if (!force && now - lastUploadRender < 150) return;
    lastUploadRender = now;

    var list = $('uploads');
    list.textContent = '';
    uploads.forEach(function (item) {
      var row = el('li', 'row');
      row.appendChild(el('span', 'badge', OD.extensionBadge(item.file.name)));
      var info = el('div');
      info.appendChild(el('div', 'name', item.path));
      var meta = el('div', 'meta');
      if (item.status === 'uploading') {
        var eta = item.speed > 0 ? (item.file.size - item.loaded) / item.speed : null;
        meta.textContent = transferMeta(item.loaded, item.file.size, item.speed, eta);
      } else if (item.status === 'queued') {
        meta.textContent = T.queued + ' · ' + OD.formatBytes(item.file.size);
      } else if (item.status === 'done') {
        meta.textContent = T.done + ' · ' + OD.formatBytes(item.file.size);
      } else if (item.status === 'cancelled') {
        meta.textContent = T.cancelled;
      } else {
        meta.textContent = item.message;
        meta.classList.add('error');
      }
      info.appendChild(meta);
      row.appendChild(info);

      if (item.status === 'queued' || item.status === 'uploading') {
        var cancel = el('button', 'btn small', T.cancel);
        cancel.type = 'button';
        cancel.addEventListener('click', function () { cancelUpload(item); });
        row.appendChild(cancel);
      } else {
        row.appendChild(el('span'));
      }
      if (item.status === 'uploading') {
        row.appendChild(progressBar(item.file.size ? item.loaded / item.file.size : 0));
      }
      list.appendChild(row);
    });

    var total = uploads.length;
    var finished = uploads.filter(function (u) { return u.status === 'done'; }).length;
    $('uploads-bar').hidden = total === 0;
    $('uploads-summary').textContent = T.summary(finished, total);
    $('cancel-all').hidden = activeUploads() === 0;
  }

  /* ---------- picking files & folders ---------- */
  function fromInput(input) {
    var out = [];
    Array.prototype.forEach.call(input.files, function (file) {
      out.push({ file: file, path: file.webkitRelativePath || file.name });
    });
    input.value = '';
    return out;
  }

  function readAllEntries(reader) {
    return new Promise(function (resolve, reject) {
      var all = [];
      (function next() {
        reader.readEntries(function (batch) {
          if (!batch.length) resolve(all);
          else { all = all.concat(Array.prototype.slice.call(batch)); next(); }
        }, reject);
      })();
    });
  }

  function walkEntry(entry, prefix) {
    if (entry.isFile) {
      return new Promise(function (resolve) {
        entry.file(function (file) { resolve([{ file: file, path: prefix + entry.name }]); },
                   function () { resolve([]); });
      });
    }
    if (entry.isDirectory) {
      return readAllEntries(entry.createReader()).then(function (children) {
        return Promise.all(children.map(function (c) { return walkEntry(c, prefix + entry.name + '/'); }));
      }).then(function (nested) {
        return nested.reduce(function (a, b) { return a.concat(b); }, []);
      }).catch(function () { return []; });
    }
    return Promise.resolve([]);
  }

  function fromDrop(dataTransfer) {
    var items = dataTransfer.items;
    if (items && items.length && items[0].webkitGetAsEntry) {
      var entries = [];
      for (var i = 0; i < items.length; i++) {
        var entry = items[i].webkitGetAsEntry();
        if (entry) entries.push(entry);
      }
      return Promise.all(entries.map(function (e) { return walkEntry(e, ''); })).then(function (lists) {
        return lists.reduce(function (a, b) { return a.concat(b); }, []);
      });
    }
    return Promise.resolve(Array.prototype.map.call(dataTransfer.files, function (f) {
      return { file: f, path: f.name };
    }));
  }

  /* ---------- download all ---------- */
  function downloadAll() {
    if (!state) return;
    state.files.forEach(function (file, i) {
      setTimeout(function () {
        var a = document.createElement('a');
        a.href = '/api/files/' + encodeURIComponent(file.id);
        a.setAttribute('download', file.name);
        document.body.appendChild(a);
        a.click();
        a.remove();
      }, i * 600);
    });
  }

  /* ---------- wire up ---------- */
  function init() {
    var pin = $('pin');
    pin.addEventListener('input', function () {
      var clean = OD.normalizePin(pin.value);
      if (pin.value !== clean) pin.value = clean;
      if (clean.length === 6) submitPin();
    });
    $('pin-form').addEventListener('submit', function (e) { e.preventDefault(); submitPin(); });
    $('ask-access').addEventListener('click', askAccess);
    $('ask-cancel').addEventListener('click', function () { stopAsking(); setAskMessage(''); });

    $('pick-files').addEventListener('click', function () { $('input-files').click(); });
    $('pick-folder').addEventListener('click', function () { $('input-folder').click(); });
    $('input-files').addEventListener('change', function (e) { enqueue(fromInput(e.target)); });
    $('input-folder').addEventListener('change', function (e) { enqueue(fromInput(e.target)); });
    $('cancel-all').addEventListener('click', function () { uploads.slice().forEach(cancelUpload); });
    $('download-all').addEventListener('click', downloadAll);

    var drop = $('drop');
    ['dragenter', 'dragover'].forEach(function (name) {
      drop.addEventListener(name, function (e) { e.preventDefault(); drop.classList.add('over'); });
    });
    ['dragleave', 'drop'].forEach(function (name) {
      drop.addEventListener(name, function (e) { e.preventDefault(); drop.classList.remove('over'); });
    });
    drop.addEventListener('drop', function (e) {
      fromDrop(e.dataTransfer).then(function (entries) { if (entries.length) enqueue(entries); });
    });
    drop.addEventListener('keydown', function (e) {
      if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); $('input-files').click(); }
    });
    // A file dropped outside the zone must not make the browser navigate away from the page.
    window.addEventListener('dragover', function (e) { e.preventDefault(); });
    window.addEventListener('drop', function (e) { e.preventDefault(); });

    $('logout').addEventListener('click', function () {
      api('/api/logout', { method: 'POST' }).then(function () {
        lastRevision = -1;
        showLocked();
      });
    });

    if (location.hash === '#invalid') setPinMessage(T.badLink, true);
    else if (location.hash === '#locked') setPinMessage(T.lockedLink, true);

    poll();
  }

  init();
})();
