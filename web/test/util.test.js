'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const OD = require('../util.js');

test('formatBytes', () => {
  assert.equal(OD.formatBytes(0), '0 B');
  assert.equal(OD.formatBytes(1023), '1023 B');
  assert.equal(OD.formatBytes(1024), '1,0 KB');
  assert.equal(OD.formatBytes(1536), '1,5 KB');
  assert.equal(OD.formatBytes(5 * 1024 * 1024), '5,0 MB');
  assert.equal(OD.formatBytes(150 * 1024 * 1024), '150 MB');
  assert.equal(OD.formatBytes(3 * 1024 ** 3), '3,0 GB');
  assert.equal(OD.formatBytes(-1), '—');
  assert.equal(OD.formatBytes(NaN), '—');
  assert.equal(OD.formatBytes('12'), '—');
});

test('formatSpeed', () => {
  assert.equal(OD.formatSpeed(2048), '2,0 KB/s');
  assert.equal(OD.formatSpeed(0), '—');
  assert.equal(OD.formatSpeed(undefined), '—');
});

test('formatEta', () => {
  assert.equal(OD.formatEta(0), '0 s');
  assert.equal(OD.formatEta(42), '42 s');
  assert.equal(OD.formatEta(125), '2 min 05 s');
  assert.equal(OD.formatEta(3725), '1 h 02 min');
  assert.equal(OD.formatEta(null), '—');
  assert.equal(OD.formatEta(-5), '—');
});

test('normalizePin keeps six digits only', () => {
  assert.equal(OD.normalizePin('12 34-56'), '123456');
  assert.equal(OD.normalizePin('1234567890'), '123456');
  assert.equal(OD.normalizePin('abc'), '');
  assert.equal(OD.normalizePin(null), '');
});

test('extensionBadge', () => {
  assert.equal(OD.extensionBadge('photo.jpg'), 'JPG');
  assert.equal(OD.extensionBadge('archive.tar.gz'), 'GZ');
  assert.equal(OD.extensionBadge('README'), 'PLIK');
  assert.equal(OD.extensionBadge('.bashrc'), 'PLIK');
  assert.equal(OD.extensionBadge('weird.verylongext'), 'PLIK');
  assert.equal(OD.extensionBadge('trailing.'), 'PLIK');
});

test('uploadUrl encodes nested paths and special characters', () => {
  assert.equal(OD.uploadUrl('a.txt'), '/api/upload?name=a.txt');
  assert.equal(OD.uploadUrl('Trip/Day 1/a&b.txt'), '/api/upload?name=Trip%2FDay%201%2Fa%26b.txt');
  assert.equal(OD.uploadUrl('../x'), '/api/upload?name=..%2Fx');
});

test('SpeedMeter smooths readings', () => {
  const m = new OD.SpeedMeter();
  assert.equal(m.update(0, 0), 0);
  assert.equal(m.update(500, 100), 0); // too soon: no reading yet
  assert.equal(m.update(1000, 1000), 1000);
  assert.equal(m.update(4000, 2000), 1800); // 0.6 * 1000 + 0.4 * 3000
});

test('errorMessage', () => {
  assert.match(OD.errorMessage(413, 'too_large'), /limit/);
  assert.match(OD.errorMessage(507, 'insufficient_storage'), /miejsca/);
  assert.match(OD.errorMessage(401, 'unauthorized'), /Sesja/);
  assert.match(OD.errorMessage(500, null), /500/);
});
