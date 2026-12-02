/* Pure helpers shared by the page and by the node tests. No DOM access in here. */
(function (root, factory) {
  if (typeof module === 'object' && module.exports) module.exports = factory();
  else root.OD = factory();
})(typeof self !== 'undefined' ? self : this, function () {
  'use strict';

  var UNITS = ['B', 'KB', 'MB', 'GB', 'TB'];

  function formatBytes(n) {
    if (typeof n !== 'number' || !isFinite(n) || n < 0) return '—';
    if (n < 1024) return Math.round(n) + ' B';
    var i = Math.min(UNITS.length - 1, Math.floor(Math.log(n) / Math.log(1024)));
    var value = n / Math.pow(1024, i);
    var text = value >= 100 ? String(Math.round(value)) : value.toFixed(1).replace('.', ',');
    return text + ' ' + UNITS[i];
  }

  function formatSpeed(bytesPerSec) {
    if (typeof bytesPerSec !== 'number' || !isFinite(bytesPerSec) || bytesPerSec <= 0) return '—';
    return formatBytes(bytesPerSec) + '/s';
  }

  function pad2(n) { return n < 10 ? '0' + n : String(n); }

  function formatEta(seconds) {
    if (typeof seconds !== 'number' || !isFinite(seconds) || seconds < 0) return '—';
    var s = Math.round(seconds);
    if (s < 60) return s + ' s';
    if (s < 3600) return Math.floor(s / 60) + ' min ' + pad2(s % 60) + ' s';
    return Math.floor(s / 3600) + ' h ' + pad2(Math.floor((s % 3600) / 60)) + ' min';
  }

  /** Keeps digits only, at most 6 (the PIN length). */
  function normalizePin(text) {
    return String(text == null ? '' : text).replace(/\D+/g, '').slice(0, 6);
  }

  /** Short label shown on the file badge, derived from the extension. */
  function extensionBadge(name) {
    var s = String(name || '');
    var dot = s.lastIndexOf('.');
    if (dot <= 0 || dot === s.length - 1) return 'PLIK';
    var ext = s.slice(dot + 1);
    if (ext.length > 4 || /[^A-Za-z0-9]/.test(ext)) return 'PLIK';
    return ext.toUpperCase();
  }

  /** Upload endpoint; the (possibly nested) path travels as an encoded query parameter. */
  function uploadUrl(path) {
    return '/api/upload?name=' + encodeURIComponent(path);
  }

  /** Smooths instantaneous speed readings (same 60/40 blend the server uses). */
  function SpeedMeter() {
    this.last = null;
    this.speed = 0;
  }
  SpeedMeter.prototype.update = function (loaded, nowMs) {
    if (this.last === null) {
      this.last = { loaded: loaded, now: nowMs };
      return 0;
    }
    var dt = nowMs - this.last.now;
    if (dt < 300) return this.speed;
    var instant = ((loaded - this.last.loaded) * 1000) / dt;
    this.speed = this.speed === 0 ? instant : this.speed * 0.6 + instant * 0.4;
    this.last = { loaded: loaded, now: nowMs };
    return this.speed;
  };

  /** Maps a failed API response to a message the user can act on. */
  function errorMessage(status, code) {
    if (status === 413 || code === 'too_large') return 'Plik jest większy niż limit odbiorcy.';
    if (status === 507 || code === 'insufficient_storage') return 'Brak wolnego miejsca na urządzeniu odbiorcy.';
    if (code === 'invalid_name') return 'Nazwa pliku jest niedozwolona.';
    if (code === 'upload_disabled') return 'To urządzenie nie przyjmuje plików.';
    if (code === 'cancelled') return 'Anulowano na urządzeniu odbiorcy.';
    if (status === 401) return 'Sesja wygasła. Wpisz kod ponownie.';
    return 'Nie udało się wysłać pliku (błąd ' + status + ').';
  }

  return {
    formatBytes: formatBytes,
    formatSpeed: formatSpeed,
    formatEta: formatEta,
    normalizePin: normalizePin,
    extensionBadge: extensionBadge,
    uploadUrl: uploadUrl,
    SpeedMeter: SpeedMeter,
    errorMessage: errorMessage
  };
});
