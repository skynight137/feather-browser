// ==UserScript==
// @name         Cookie Import
// @namespace    feather.examples
// @version      1.0
// @description  Import cookies for this site from pasted Cookie-Editor JSON, Netscape cookies.txt, or Header String (including HttpOnly)
// @match        *://*/*
// @grant        GM_cookie
// @grant        GM_registerMenuCommand
// @grant        GM_notification
// @run-at       document-idle
// ==/UserScript==

// Companion to cookie-export.user.js, interoperable with Cookie-Editor
// (xib247/cookie-editor). Paste any of its export formats:
//   JSON        — bare array [{ name, value, domain, path, secure,
//                 httpOnly, sameSite, session, hostOnly, expirationDate,
//                 storeId }, ...] (storeId is ignored on import)
//   Netscape    — cookies.txt lines, incl. the #HttpOnly_ prefix
//   Header String — name=value; name2=value2
// The Feather v1.2 wrapper { url, domain, exportedAt, cookies: [...] } is
// also accepted for backward compatibility. Attributes are passed through
// when present and non-null; Header String carries name=value only. Import
// is limited to the current site: cookies whose domain does not cover this
// host are skipped and reported, never planted on another origin. The
// browser asks for your confirmation the first time this script touches
// cookies on each site — imported cookies can carry a login session, so
// only import exports you trust.

(function () {
  'use strict';

  function notify(text) {
    GM_notification({ title: 'Cookie Import', text: text });
  }

  var NAME_RE = /^[!#$%&'*+\-.^_`|~0-9A-Za-z]+$/;
  var ATTRIBUTE_NAMES = {
    expires: true, 'max-age': true, path: true, domain: true,
    secure: true, httponly: true, samesite: true, partitioned: true,
  };

  function domainCoversHost(domain, host) {
    var d = String(domain).trim().toLowerCase().replace(/^\./, '');
    var h = String(host).toLowerCase();
    return d !== '' && (h === d || h.endsWith('.' + d));
  }

  // Returns { cookies: [...], skipped: [reason, ...] }.
  function parseImport(text) {
    var cookies = [];
    var skipped = [];
    var seen = {};
    function add(raw) {
      if (!raw || typeof raw !== 'object') {
        skipped.push('not an object');
        return;
      }
      var name = typeof raw.name === 'string' ? raw.name.trim() : '';
      var value = raw.value == null ? '' : String(raw.value);
      if (!NAME_RE.test(name)) {
        skipped.push('invalid name "' + name + '"');
        return;
      }
      if (/[;\r\n]/.test(value)) {
        skipped.push(name + ': invalid value');
        return;
      }
      if (seen[name]) {
        skipped.push(name + ': duplicate, kept first');
        return;
      }
      var cookie = { name: name, value: value };
      if (typeof raw.domain === 'string' && raw.domain.trim() !== '') {
        if (!domainCoversHost(raw.domain, location.hostname)) {
          skipped.push(name + ': domain ' + raw.domain +
            ' does not cover ' + location.hostname);
          return;
        }
        // hostOnly cookies must not carry a Domain attribute, or they turn
        // into domain cookies covering subdomains.
        if (raw.hostOnly !== true) cookie.domain = raw.domain.trim();
      }
      if (typeof raw.path === 'string' && raw.path.trim() !== '' &&
          !/[;\r\n]/.test(raw.path)) {
        cookie.path = raw.path.trim();
      }
      if (raw.secure === true || raw.secure === 'true') cookie.secure = true;
      if (raw.httpOnly === true || raw.httpOnly === 'true') {
        cookie.httpOnly = true;
      }
      if (typeof raw.sameSite === 'string') {
        var sameSite = raw.sameSite.trim().toLowerCase();
        if (sameSite === 'lax') cookie.sameSite = 'Lax';
        else if (sameSite === 'strict') cookie.sameSite = 'Strict';
        else if (sameSite === 'none' || sameSite === 'no_restriction') {
          cookie.sameSite = 'None';
          // SameSite=None cookies are rejected without Secure.
          cookie.secure = true;
        }
      }
      var expiration = raw.expirationDate != null
        ? Number(raw.expirationDate)
        : (raw.expiration != null ? Number(raw.expiration) : NaN);
      if (isFinite(expiration) && expiration > 0) {
        // Accept seconds (Cookie-Editor / Chrome / Netscape) or ms.
        cookie.expirationDate = expiration > 1e12
          ? Math.floor(expiration / 1000)
          : Math.floor(expiration);
      }
      if (raw.session === true) {
        cookie.session = true;
        delete cookie.expirationDate;
      }
      seen[name] = true;
      cookies.push(cookie);
    }

    var trimmed = text.trim();
    if (trimmed.startsWith('{') || trimmed.startsWith('[')) {
      var parsed = JSON.parse(trimmed);
      var list = Array.isArray(parsed) ? parsed : parsed && parsed.cookies;
      if (!Array.isArray(list)) {
        throw new Error('JSON has no cookies array');
      }
      list.forEach(add);
    } else if (/(^|\n)\s*(#HttpOnly_|[^\s#][^\n]*\t[^\n]*\t)/.test(trimmed)) {
      // Netscape cookies.txt:
      // domain \t includeSubdomains \t path \t secure \t expiration \t
      // name \t value, with #HttpOnly_ prefixing HttpOnly lines.
      trimmed.split(/\r?\n/).forEach(function (line) {
        var row = line.trimStart();
        if (row === '') return;
        var httpOnly = row.startsWith('#HttpOnly_');
        if (httpOnly) row = row.substring('#HttpOnly_'.length);
        if (row.startsWith('#')) return;
        var fields = row.split('\t');
        if (fields.length < 6) {
          skipped.push('invalid Netscape line: "' + row.slice(0, 40) + '"');
          return;
        }
        var expiration = Number(fields[4]);
        add({
          domain: fields[0].trim(),
          hostOnly: fields[1].trim().toLowerCase() !== 'true',
          path: fields[2].trim(),
          secure: fields[3].trim().toLowerCase() === 'true',
          expirationDate: expiration > 0 ? expiration : null,
          session: !(expiration > 0),
          name: fields[5].trim(),
          value: fields.slice(6).join('\t'),
          httpOnly: httpOnly,
        });
      });
    } else {
      trimmed.split(';').forEach(function (part) {
        var pair = part.trim();
        if (pair === '') return;
        var eq = pair.indexOf('=');
        if (eq <= 0) {
          skipped.push('not name=value: "' + pair.slice(0, 40) + '"');
          return;
        }
        var name = pair.slice(0, eq).trim();
        if (ATTRIBUTE_NAMES[name.toLowerCase()]) {
          skipped.push(name + ': attribute, not a cookie');
          return;
        }
        add({ name: name, value: pair.slice(eq + 1).trim() });
      });
    }
    return { cookies: cookies, skipped: skipped };
  }

  async function importCookies() {
    var pasted = prompt(
      'Paste cookies for ' + location.hostname +
      ' (Cookie-Editor JSON, Netscape cookies.txt, or Header String):', ''
    );
    if (pasted == null || pasted.trim() === '') return;

    var result;
    try {
      result = parseImport(pasted);
    } catch (e) {
      notify('Could not parse import: ' + (e && e.message || e));
      return;
    }
    if (!result.cookies.length) {
      notify('No importable cookies' +
        (result.skipped.length ? ' (' + result.skipped.join('; ') + ')' : ''));
      return;
    }

    // Confirm with names only — values are session material and stay out
    // of dialogs/notifications.
    var names = result.cookies.map(function (c) { return c.name; });
    var message = 'Import ' + result.cookies.length + ' cookie(s) for ' +
      location.hostname + '?\n\n' + names.join(', ');
    if (result.skipped.length) {
      message += '\n\nSkipped ' + result.skipped.length + ': ' +
        result.skipped.join('; ');
    }
    if (!confirm(message)) return;

    var ok = 0;
    var failed = [];
    for (var i = 0; i < result.cookies.length; i++) {
      var cookie = result.cookies[i];
      try {
        await GM.cookie('set', Object.assign({ url: location.href }, cookie));
        ok++;
      } catch (e) {
        failed.push(cookie.name + ' (' + (e && e.message || e) + ')');
      }
    }
    notify('Imported ' + ok + '/' + result.cookies.length + ' cookies for ' +
      location.hostname +
      (failed.length ? '; failed: ' + failed.join('; ') : ''));
    if (ok > 0 && confirm('Reload the page to use the imported cookies?')) {
      location.reload();
    }
  }

  GM_registerMenuCommand('Import cookies', function () {
    importCookies().catch(function (e) {
      notify(String(e && e.message || e));
    });
  });
})();
