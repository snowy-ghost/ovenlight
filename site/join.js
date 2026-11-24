// Reads the invite from the fragment (#v=1&control=...&key=..., or v=2&group=1 for a group
// invite, which has no to), the same fields as
// ovenlight://join?..., and never sends it anywhere: no requests, no storage, no analytics
// (the page's Content-Security-Policy blocks them too). Reaching this page means the link
// didn't open Ovenlight, so it offers the way to get the app and, for one who has it, Open in
// Ovenlight, and on iPhone Copy Invite to paste into Ovenlight too. On iPhone, Open in
// Ovenlight links to the same page on open.ovenlight.app: iOS opens the app for a tapped link
// only to another domain than the page's, and only an app the domain names, so the key never
// goes into an ovenlight: link, which any app can claim. Reached there, the link didn't open
// Ovenlight either, so the page offers the rest: it drops Open in Ovenlight and the
// question that button answered.
(function () {
  "use strict";

  // An iPad runs the iPhone app, and iPadOS Safari sends a Mac's user agent by default.
  var onIPhone = /iPhone|iPad/.test(navigator.userAgent) ||
    (/Macintosh/.test(navigator.userAgent) && navigator.maxTouchPoints > 1);
  var onAndroid = /Android/.test(navigator.userAgent);
  var onOpenHost = location.hostname === "open.ovenlight.app";
  var opensOnIPhone = onIPhone && !onOpenHost;

  // A display label, as the iPhone shows one (InviteLink.label): no control or format
  // characters (Swift's controlCharacters, so no bidi overrides) except the joiners emoji and
  // scripts such as Persian need (U+200C, U+200D) and the tags in flags like England's
  // (U+E0020 to U+E007F), a line or paragraph separator read as a space, trimmed, at most 64
  // characters of at most 16 scalars each, and "" unless a character shows (not a default
  // ignorable, format or white space character, nor the blank braille pattern U+2800).
  function label(text) {
    var scalars = Array.from((text || "").replace(/(?![\u200C\u200D\u{E0020}-\u{E007F}])[\p{Cc}\p{Cf}]/gu, "").replace(/[\p{Zl}\p{Zp}]/gu, " "));
    var clean = scalars.slice(0, 64 * 16).join("").trim();
    // Without Intl.Segmenter, each code point counts as a character.
    var chars = typeof Intl.Segmenter === "function"
      ? Array.from(new Intl.Segmenter().segment(clean), function (part) { return part.segment; })
      : Array.from(clean);
    var kept = "";
    for (var i = 0; i < chars.length && i < 64; i++) {
      var marks = Array.from(chars[i]);
      kept += marks.slice(0, 16).join("");
      // Cut short, a character can end in a joiner that would take in the next one.
      if (marks.length > 16) break;
    }
    return /[^\p{Default_Ignorable_Code_Point}\p{Cf}\p{White_Space}\u2800]/u.test(kept) ? kept : "";
  }

  var inviteLink = "";
  var about = document.getElementById("about").textContent;

  // Copies the invite link, with the clipboard API or else the selection copy older in-app
  // browsers have. The button says Copied only when one worked.
  function copy() {
    var button = document.getElementById("copy");
    function copied() { button.textContent = "Copied"; }
    function selected() {
      var box = document.createElement("textarea");
      box.value = inviteLink;
      box.setAttribute("readonly", "");
      box.style.position = "fixed";
      box.style.opacity = "0";
      document.body.appendChild(box);
      box.select();
      box.setSelectionRange(0, inviteLink.length);
      try { if (document.execCommand("copy")) copied(); } catch (e) { /* stays Copy Invite */ }
      document.body.removeChild(box);
    }
    if (navigator.clipboard && navigator.clipboard.writeText) navigator.clipboard.writeText(inviteLink).then(copied, selected);
    else selected();
  }
  document.getElementById("copy").addEventListener("click", copy);

  // Also on a fragment change, since a page already open in a tab doesn't reload for one.
  function render() {
    var params = new URLSearchParams(location.hash.slice(1));
    var required = ["control", "key", "app", "invite", "host"];
    var isGroup = params.get("v") === "2" && params.get("group") === "1";
    var isInvite = (params.get("v") === "1" || isGroup) && required.every(function (name) { return params.get(name); });
    var title = "You're invited to an app on Ovenlight";
    var guest = "";
    var aboutText = about;
    if (isInvite) {
      var owner = label(params.get("owner")) || "Someone";
      var app = label(params.get("name")) || label(params.get("app"));
      title = isGroup ? owner + " shared " + app + " with a group" : owner + " invited you to " + app;
      guest = isGroup ? "" : label(params.get("to"));
      // A trial's share link adds trial=1, which anyone can add to a link: it changes the
      // words only, and they promise nothing a faked link could misuse.
      if (!isGroup && params.get("trial") === "1") aboutText = app + " runs on a 7-day trial server. Ovenlight opens it full screen, behind your phone's lock. There's no account to create.";
      // Rebuilt from the parsed fields, so a "#" or anything else in a crafted link stays
      // inside a field's value. On Android, an intent: link names Ovenlight's package, since
      // any app can claim the ovenlight: scheme, and carries the fields in its fragment,
      // which Android 10 to 12 leave out when they log the link. On iPhone, the link to
      // copy is the invite link as it came, on ovenlight.app, which Join with Invite takes
      // as pasted and which still opens Ovenlight from a message.
      var fields = params.toString();
      if (onAndroid) document.getElementById("open").href = "intent://join#" + fields + "#Intent;scheme=ovenlight;package=com.snowyghost.ovenlight;end";
      if (opensOnIPhone) document.getElementById("open").href = "https://open.ovenlight.app/join#" + fields;
      inviteLink = "https://ovenlight.app/join" + location.hash;
    }
    document.getElementById("open").hidden = !onAndroid && !opensOnIPhone;
    document.getElementById("copy").hidden = !onIPhone;
    document.getElementById("have").hidden = document.getElementById("open").hidden;
    document.getElementById("copy").textContent = "Copy Invite";
    document.getElementById("paste").hidden = !onIPhone;
    // Inside another app's WebView ("; wv)" in its user agent, which Chrome and Custom Tabs
    // leave out), the app may ignore the intent: link, so the page says how to get to Chrome.
    document.getElementById("browser").hidden = !(onAndroid && /; wv\)/.test(navigator.userAgent));
    document.getElementById("title").textContent = title;
    document.getElementById("about").textContent = aboutText;
    document.title = isInvite ? title + " · Ovenlight" : title;
    // Ovenlight is for iPhone and Android; elsewhere the button would do nothing.
    var onPhone = onIPhone || onAndroid;
    document.getElementById("invite").hidden = !isInvite || !onPhone;
    document.getElementById("elsewhere").hidden = !isInvite || onPhone;
    document.getElementById("missing").hidden = isInvite;
    var invitee = document.getElementById("for");
    invitee.textContent = "This invite is for " + guest + ".";
    invitee.hidden = !guest;
    document.getElementById("once").textContent = isInvite && isGroup
      ? "This group link works for up to 10 phones for 3 days, so open it as soon as you can. You'll type your own name when you join. If it runs out, ask for a new one. This page doesn't send your invite anywhere."
      : "The invite expires, so open it as soon as you can. If it runs out, ask for a new one. This page doesn't send your invite anywhere.";
  }
  render();
  window.addEventListener("hashchange", render);

  // A phone gets its own store's badge, and anywhere else both show.
  document.getElementById("ask").hidden = onAndroid;
  document.getElementById("ask-play").hidden = onIPhone;
})();
