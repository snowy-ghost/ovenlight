// The bridge from a box page in Ovenlight to Claude's app. A box's Connect Claude opens
// #u=<the box's MCP URL>&k=<six-digit sign-in code>, its Fix with Claude opens
// #fix=<the app's name>, and the bind prompt in Claude's chat links to
// #bind=<bind code>&app=<the app's name>. The page reads the fragment once, then clears
// it, so a reload or the history shows none of it, and sends it nowhere but Add to
// Claude's link and the clipboard: no requests, no storage (the page's
// Content-Security-Policy blocks them too). Its links go to claude.ai paths that Claude's
// apps claim (/customize/connectors with modal=add-custom-connector, and /new): a
// universal link on iPhone, and on Android an intent: link naming Claude's package.
(function () {
  "use strict";

  var onAndroid = /Android/.test(navigator.userAgent);
  var CODE_LIFE = 5 * 60 * 1000; // the box's sign-in window, from the tap that opened this page

  // Spaces are %20, never +: Claude's app shows + signs as typed.
  var GUIDE = "Read the Ovenlight guide first. ";
  var RULES = "Keep everything on the box. Ovenlight already tells the app who's using it, so no sign-up or login.";
  var IDEAS = {
    daily: GUIDE + "Make an app that asks my friend and me one question a day, from a list built into the app. Neither of us sees the other's answer until we've both answered, and it keeps our history. " + RULES,
    pick: GUIDE + "Make an app where my friend and I each add places to eat (or movies), swipe yes or no on each other's picks, and see only our matches. " + RULES,
    score: GUIDE + "Make a scoreboard for my friend and me: either of us logs who won each game, and it shows our all-time record, the current streak and a line of trash talk from the winner. " + RULES,
    iou: GUIDE + "Make a ledger of who owes whom between my friend and me for a trip or a week of groceries: either of us adds what we paid and how to split it, it keeps a running balance on the box, and Settle up clears it. " + RULES,
    else: GUIDE + "Keep everything on the box, and Ovenlight already tells the app who's using it, so no sign-up or login. Make an app for my friend and me that ",
  };

  function claude(pathAndQuery) {
    return onAndroid
      ? "intent://claude.ai" + pathAndQuery + "#Intent;scheme=https;package=com.anthropic.claude;end"
      : "https://claude.ai" + pathAndQuery;
  }
  function message(text) { return claude("/new?q=" + encodeURIComponent(text)); }

  // A display label, as join.js makes one: no control or format characters except the
  // joiners and flag tags, trimmed, at most 64 characters.
  function label(text) {
    var clean = (text || "").replace(/(?![‌‍\u{E0020}-\u{E007F}])[\p{Cc}\p{Cf}]/gu, "").trim();
    var chars = typeof Intl.Segmenter === "function"
      ? Array.from(new Intl.Segmenter().segment(clean), function (part) { return part.segment; })
      : Array.from(clean);
    return chars.slice(0, 64).join("");
  }

  // Only a box's own address: https on a Tailscale Funnel host, at its MCP path, so a
  // crafted link can't point Add to Claude at another server.
  function boxURL(text) {
    var url;
    try { url = new URL(text); } catch (e) { return null; }
    var ok = url.protocol === "https:" && !url.username && !url.password && !url.port &&
      /\.ts\.net$/.test(url.hostname) && /^\/mcp(\/|$)/.test(url.pathname);
    return ok ? url.href : null;
  }

  var params = new URLSearchParams(location.hash.slice(1));
  history.replaceState(null, "", location.pathname + location.search);

  var mcp = boxURL(params.get("u"));
  var code = params.get("k") || "";
  var app = label(params.get("fix"));
  var bind = params.get("bind") || "";
  var box = label(params.get("app"));

  if (/^[A-HJKMNP-Z2-9]{3}-[A-HJKMNP-Z2-9]{3}$/.test(bind) && box) {
    // The bind code rides only in this page's fragment and the clipboard: the link to
    // Ovenlight names the app, nothing secret, since on iPhone any app can claim the
    // ovenlight: scheme. On Android an intent: link names Ovenlight's package.
    var onIPhone = /iPhone|iPad/.test(navigator.userAgent) || (/Macintosh/.test(navigator.userAgent) && navigator.maxTouchPoints > 1);
    var query = "open?app=" + encodeURIComponent(box);
    var open = document.getElementById("open-box");
    open.href = onAndroid
      ? "intent://" + query + "#Intent;scheme=ovenlight;package=com.snowyghost.ovenlight;end"
      : "ovenlight://" + query;
    open.addEventListener("click", function () {
      if (navigator.clipboard && navigator.clipboard.writeText) navigator.clipboard.writeText(bind).catch(function () {});
    });
    // Ovenlight is for iPhone and Android; elsewhere the button would do nothing.
    var onPhone = onIPhone || onAndroid;
    open.hidden = !onPhone;
    document.getElementById("bind-steps").hidden = !onPhone;
    document.getElementById("bind-typed").hidden = !onPhone;
    document.getElementById("bind-elsewhere").hidden = onPhone;
    Array.prototype.forEach.call(document.querySelectorAll("[data-bind]"), function (e) { e.textContent = bind; });
    document.getElementById("title").textContent = document.title = "Finish connecting Claude";
    document.getElementById("bind").hidden = false;
  } else if (mcp && /^[0-9]{6}$/.test(code)) {
    // The code rides in the connector's URL, so the box's sign-in page only asks to let
    // Claude in. The tap copies it too, for a sign-in page that asks for it anyway.
    var withCode = new URL(mcp);
    withCode.pathname = "/mcp/" + code;
    var add = document.getElementById("add");
    add.href = claude("/customize/connectors?modal=add-custom-connector&connectorName=Ovenlight&connectorUrl=" + encodeURIComponent(withCode.href));
    add.addEventListener("click", function () {
      if (navigator.clipboard && navigator.clipboard.writeText) navigator.clipboard.writeText(code).catch(function () {});
    });
    var shown = document.getElementById("code");
    [code.slice(0, 3), code.slice(3)].forEach(function (group) {
      var span = document.createElement("span");
      span.textContent = group;
      shown.appendChild(span);
    });
    Array.prototype.forEach.call(document.querySelectorAll("[data-idea]"), function (link) {
      link.href = message(IDEAS[link.getAttribute("data-idea")]);
    });
    document.getElementById("connect").hidden = false;

    // A timer can sleep while the page is in the background, so the clock decides.
    var ends = Date.now() + CODE_LIFE;
    var expire = function () {
      if (Date.now() < ends) return;
      document.getElementById("code-line").hidden = true;
      document.getElementById("code-gone").hidden = false;
      shown.textContent = "";
    };
    setTimeout(expire, CODE_LIFE + 1000);
    document.addEventListener("visibilitychange", expire);
  } else if (app) {
    var title = "Fix " + app + " with Claude";
    document.getElementById("title").textContent = title;
    document.title = title;
    document.getElementById("open-claude").href = message(GUIDE + "My Ovenlight app " + app + " isn't working right. Run check_app and read its logs, then find the problem and fix it. Here's what I see: ");
    document.getElementById("fix").hidden = false;
  } else {
    document.getElementById("broken").hidden = false;
  }
})();
