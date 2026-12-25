// ==UserScript==
// @name         Cookie Import
// @namespace    feather.examples
// @version      1.2
// @description  DEPRECATED, use cookie-editor.user.js — Import cookies for this site from pasted Cookie-Editor JSON, Header String, or Netscape cookies.txt (including HttpOnly)
// @match        *://*/*
// @grant        GM_cookie
// @grant        GM_registerMenuCommand
// @grant        GM_notification
// @run-at       document-idle
// @updateURL    https://raw.githubusercontent.com/skynight137/feather-browser/feat/userscripts/docs/examples/cookie-import.user.js
// @downloadURL  https://raw.githubusercontent.com/skynight137/feather-browser/feat/userscripts/docs/examples/cookie-import.user.js
// ==/UserScript==

// DEPRECATED: export and import now live in one script,
// docs/examples/cookie-editor.user.js — install that and remove
// this one. This copy keeps working but gets no new features.

// Companion to cookie-export.user.js, interoperable with Cookie-Editor
// (xib247/cookie-editor). Paste any of its export formats:
//   JSON        — bare array [{ name, value, domain, path, secure,
//                 httpOnly, sameSite, session, hostOnly, expirationDate,
//                 storeId }, ...] (storeId is ignored on import)
//   Header String — name=value; name2=value2
//   Netscape cookies.txt — curl/wget tab-separated lines (domain,
//                 include-subdomains, path, secure, expiry epoch, name,
//                 value), # comment lines, #HttpOnly_ domain prefix;
//                 expiry 0 imports as a session cookie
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

  function looksNetscape(text) {
    return /^#\s*Netscape HTTP Cookie File/im.test(text) ||
      /^#HttpOnly_/m.test(text) ||
      text.split(/\r?\n/).some(function (line) {
        var f = line.split('\t');
        return f.length >= 7 &&
          /^(TRUE|FALSE)$/i.test(f[1].trim()) &&
          /^(TRUE|FALSE)$/i.test(f[3].trim()) &&
          /^\d+$/.test(f[4].trim());
      });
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
        : NaN;
      if (isFinite(expiration) && expiration > 0) {
        // Accept seconds (Cookie-Editor / Chrome) or ms.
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
    if (looksNetscape(trimmed)) {
      trimmed.split(/\r?\n/).forEach(function (line) {
        var raw = line.replace(/\r$/, '');
        if (raw.trim() === '') return;
        var httpOnly = false;
        if (raw.startsWith('#HttpOnly_')) {
          httpOnly = true;
          raw = raw.slice('#HttpOnly_'.length);
        } else if (raw.startsWith('#')) {
          return; // comment / header line
        }
        var f = raw.split('\t');
        if (f.length < 7) {
          // Tolerate whitespace-separated exports with the same shape.
          var w = raw.trim().split(/\s+/);
          if (w.length >= 7 && /^(TRUE|FALSE)$/i.test(w[1]) &&
              /^(TRUE|FALSE)$/i.test(w[3]) && /^\d+$/.test(w[4])) {
            f = w;
          } else {
            skipped.push('not a cookies.txt line: "' +
              raw.slice(0, 40) + '"');
            return;
          }
        }
        var expiry = parseInt(f[4].trim(), 10);
        add({
          domain: f[0].trim(),
          hostOnly: !/^TRUE$/i.test(f[1].trim()),
          path: f[2].trim() || '/',
          secure: /^TRUE$/i.test(f[3].trim()),
          expirationDate: isFinite(expiry) && expiry > 0 ? expiry : null,
          session: !(isFinite(expiry) && expiry > 0),
          name: f[5].trim(),
          value: f.slice(6).join('\t'),
          httpOnly: httpOnly,
        });
      });
    } else if (trimmed.startsWith('{') || trimmed.startsWith('[')) {
      var parsed = JSON.parse(trimmed);
      var list = Array.isArray(parsed) ? parsed : parsed && parsed.cookies;
      if (!Array.isArray(list)) {
        throw new Error('JSON has no cookies array');
      }
      list.forEach(add);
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
      ' (Cookie-Editor JSON, Header String, or Netscape cookies.txt):', ''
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
