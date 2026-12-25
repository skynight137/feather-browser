// ==UserScript==
// @name         Cookie Export
// @namespace    feather.examples
// @version      1.3
// @description  Export this site's cookies (including HttpOnly) to clipboard or a webhook, as Cookie-Editor JSON or header-string text
// @match        *://*/*
// @grant        GM_cookie
// @grant        GM_xmlhttpRequest
// @grant        GM_registerMenuCommand
// @grant        GM_unregisterMenuCommand
// @grant        GM_getValue
// @grant        GM_setValue
// @grant        GM_notification
// @grant        GM_setClipboard
// @connect      *
// @run-at       document-idle
// ==/UserScript==

// Example for Feather Browser's GM_cookie API. Cookies come from the active
// profile's native CookieManager, so HttpOnly session cookies are included.
// The browser asks for your confirmation the first time this script touches
// cookies on each site — exported cookies can carry your login session, so
// treat the export like a password.
//
// Formats (toggle in the menu, remembered per script) are the interoperable
// Cookie-Editor formats, not a Feather-proprietary shape:
//   json — bare array [{ name, value, domain, path, secure, httpOnly,
//          sameSite, session, hostOnly, expirationDate, storeId }, ...],
//          importable by Cookie-Editor (and by cookie-import.user.js)
//   text — Header String: name=value; name2=value2
// Android only exposes name=value pairs, so unknown attributes are exported
// as null (secure/httpOnly/sameSite/expirationDate/storeId) rather than
// guessed; domain defaults to the current host, path to "/", hostOnly to
// true, and session to true (no known expiry). Reinstall/update this script
// to get the Cookie-Editor JSON shape (v1.2 exported a wrapper object).

(function () {
  'use strict';

  async function getFormat() {
    const format = await GM.getValue('exportFormat', 'json');
    return format === 'text' ? 'text' : 'json';
  }

  async function collect() {
    const cookies = await GM.cookie('list', { url: location.href });
    // Cookie-Editor JSON shape: a bare array of chrome.cookies.Cookie-like
    // objects. Attributes GM_cookie actually knows pass through; unknown
    // ones stay null (Cookie-Editor's importer treats null as unset).
    return cookies.map((c) => ({
      name: c.name,
      value: c.value,
      domain: c.domain || location.hostname,
      path: c.path || '/',
      secure: c.secure != null ? c.secure : null,
      httpOnly: c.httpOnly != null ? c.httpOnly : null,
      sameSite: c.sameSite != null ? c.sameSite : null,
      session: c.session != null ? c.session : c.expirationDate == null,
      hostOnly: c.hostOnly != null ? c.hostOnly : true,
      expirationDate: c.expirationDate != null ? c.expirationDate : null,
      storeId: null,
    }));
  }

  function render(cookies, format) {
    if (format === 'text') {
      return cookies.map((c) => c.name + '=' + c.value).join('; ');
    }
    return JSON.stringify(cookies, null, 2);
  }

  function notify(text) {
    GM_notification({ title: 'Cookie Export', text: text });
  }

  let formatCommandId = null;

  async function registerFormatCommand() {
    const format = await getFormat();
    if (formatCommandId !== null) GM_unregisterMenuCommand(formatCommandId);
    formatCommandId = GM_registerMenuCommand(
      'Export format: ' + format + ' (tap to switch)',
      async () => {
        const next = (await getFormat()) === 'json' ? 'text' : 'json';
        await GM.setValue('exportFormat', next);
        await registerFormatCommand();
        notify('Export format set to ' + next);
      }
    );
  }

  async function registerCommands() {
    await registerFormatCommand();

    GM_registerMenuCommand('Export cookies to clipboard', async () => {
      try {
        const cookies = await collect();
        if (!cookies.length) {
          notify('No cookies for this site');
          return;
        }
        const format = await getFormat();
        GM_setClipboard(render(cookies, format));
        notify(cookies.length + ' cookies copied to clipboard (' + format + ')');
      } catch (e) {
        notify(String(e && e.message || e));
      }
    });

    GM_registerMenuCommand('Export cookies to webhook', async () => {
      try {
        let hook = await GM.getValue('webhookUrl', '');
        hook = prompt('Webhook URL (receives a POST)', hook || 'https://');
        if (!hook || hook === 'https://') return;
        await GM.setValue('webhookUrl', hook);
        const cookies = await collect();
        if (!cookies.length) {
          notify('No cookies for this site');
          return;
        }
        const format = await getFormat();
        GM_xmlhttpRequest({
          method: 'POST',
          url: hook,
          headers: {
            'Content-Type': format === 'text' ? 'text/plain' : 'application/json',
          },
          data: render(cookies, format),
          onload: (r) => notify(
            'Webhook replied ' + r.status + ' (' + cookies.length +
            ' cookies, ' + format + ')'
          ),
          onerror: (r) => notify('Webhook failed: ' + (r.error || r.status)),
        });
      } catch (e) {
        notify(String(e && e.message || e));
      }
    });
  }

  registerCommands();
})();
