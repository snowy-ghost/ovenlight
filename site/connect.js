// The bridge from a box page in Ovenlight to Claude's app. A box's Connect Claude opens
// #u=<the box's MCP URL>&k=<six-digit sign-in code>, and its Fix with Claude opens
// #fix=<the app's name>. The page reads the fragment once, then clears
// it, so a reload or the history shows none of it, and sends it nowhere but Add to
// Claude's link: no requests, no storage (the page's Content-Security-Policy blocks
// them too). Its links go to claude.ai paths that Claude's
// apps claim (/customize/connectors with modal=add-custom-connector, and /new): a
// universal link on iPhone, and on Android an intent: link naming Claude's package.
(function () {
  "use strict";

  var onAndroid = /Android/.test(navigator.userAgent);
  var CODE_LIFE = 5 * 60 * 1000; // the box's sign-in window, from the tap that opened this page

  // Each idea's message is the words /try shows for it, then what Claude needs to know.
  // Spaces are %20, never +: Claude's app shows + signs as typed.
  var GUIDE = "Read the Ovenlight guide first. ";
  // The guide tells Claude the rest (no logins, data on the server), so the person's own
  // words carry only where to build and to read it first.
  var RULES = "Build it on my Ovenlight trial server, and read its guide first.";
  var IDEAS = {
    daily: "Make a daily question app for my friend and me, with the questions built in. Neither of us sees the other's answer until we've both replied, and it keeps our history. " + RULES,
    pick: "Make an app where my friend and I each add places to eat or movies to watch, then swipe on each other's picks and see only our matches. " + RULES,
    score: "Make a scoreboard for my friend and me. Either of us logs who won each game, and it shows our record, our streak and a line of trash talk from the winner. " + RULES,
    else: "Make an app for my friend and me on my Ovenlight trial server (read its guide first) that ",
  };
  // What's private, said once on the page.
  var PRIVATE = "Ovenlight connects Claude to your trial server through Tailscale Funnel, which gives it one address on the public internet. Its tools work only after the one-time sign-in, and they work only on your trial server.";

  function claude(pathAndQuery) {
    return onAndroid
      ? "intent://claude.ai" + pathAndQuery + "#Intent;scheme=https;package=com.anthropic.claude;end"
      : "https://claude.ai" + pathAndQuery;
  }
  function message(text) { return claude("/new?q=" + encodeURIComponent(text)); }

  // A display label, as join.js makes one, which is how the iPhone shows a name: no control
  // or format characters except the joiners and flag tags, line and paragraph separators as
  // spaces, trimmed, at most 64 characters of at most 16 scalars each, and "" unless one shows.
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

  // Only an address shaped like a box's, as the phones take it to hand Claude's
  // add-connector link to Claude's app: https written lowercase, a name under .ts.net,
  // /mcp or /mcp/<segment>, and no port, user, query, fragment, escape or dot segment.
  // The box checks the same pattern. It keeps a crafted link off any server outside
  // ts.net, but not off another tailnet's Funnel address: the page can't tell the
  // visitor's box from any other. Claude's own add-connector prompt shows the address
  // before anything is added.
  var BOX_URL = /^https:\/\/(?:[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?\.)+[Tt][Ss]\.[Nn][Ee][Tt]\/mcp(?:\/[A-Za-z0-9_-]+)?$/;
  function boxURL(text) {
    return typeof text === "string" && BOX_URL.test(text) ? text : null;
  }

  var params = new URLSearchParams(location.hash.slice(1));
  history.replaceState(null, "", location.pathname + location.search);

  var mcp = boxURL(params.get("u"));
  var code = params.get("k") || "";
  var app = label(params.get("fix"));

  if (mcp && /^[0-9]{6}$/.test(code)) {
    // The code rides in the connector's URL, so Claude signs in with no sign-in page.
    var withCode = new URL(mcp);
    withCode.pathname = "/mcp/" + code;
    var add = document.getElementById("add");
    add.href = claude("/customize/connectors?modal=add-custom-connector&connectorName=Ovenlight&connectorUrl=" + encodeURIComponent(withCode.href));
    Array.prototype.forEach.call(document.querySelectorAll("[data-idea]"), function (link) {
      link.href = message(IDEAS[link.getAttribute("data-idea")]);
    });
    document.getElementById("private").textContent = PRIVATE;
    document.getElementById("connect").hidden = false;

    // Back from Claude after Add to Claude or an idea, the top says to leave this in-app
    // browser, naming no button: iOS 26 draws its Done as a circled ✕, and the user agent
    // can't tell it from 18. After Add to Claude, step 1 also folds to one line and step 2
    // comes into view. Show Add to Claude unfolds it, since a reload finds no box in the
    // address.
    var tapped = ""; // "add" or "idea", the last tap that left for Claude
    var folded = function (fold) {
      document.getElementById("add-step").hidden = fold;
      document.getElementById("added").hidden = !fold;
    };
    document.getElementById("add").addEventListener("click", function () { tapped = "add"; });
    Array.prototype.forEach.call(document.querySelectorAll("[data-idea]"), function (link) {
      link.addEventListener("click", function () { tapped = "idea"; });
    });
    document.getElementById("show-add").addEventListener("click", function () {
      folded(false);
      document.getElementById("add").focus();
    });

    // A timer can sleep while the page is in the background, so the clock decides.
    var ends = Date.now() + CODE_LIFE;
    var expired = false;
    var expire = function () {
      if (expired || Date.now() < ends) return;
      expired = true;
      folded(true); // a dead code can't be added
      document.getElementById("added").hidden = true;
      document.getElementById("time-gone").hidden = false;
    };
    setTimeout(expire, CODE_LIFE + 1000);
    document.addEventListener("visibilitychange", function () {
      expire();
      if (document.visibilityState !== "visible" || !tapped) return;
      var was = tapped;
      tapped = "";
      var back = document.getElementById("back");
      back.hidden = false;
      var to = back;
      if (was === "add" && !expired) {
        folded(true);
        to = document.getElementById("step-2");
      }
      to.scrollIntoView({ block: "start" });
      to.focus({ preventScroll: true });
    });
  } else if (app) {
    var title = "Fix " + app + " with Claude";
    document.getElementById("title").textContent = title;
    document.title = title;
    // Tag characters and the variation selectors after them (U+E0000 to U+E0FFF) never show
    // as text, so the name in Claude's message drops them: a link could otherwise carry
    // words to Claude that the page doesn't show. A flag like England's loses its tags there.
    var named = app.replace(/[\u{E0000}-\u{E0FFF}]/gu, "");
    document.getElementById("open-claude").href = message(GUIDE + "My Ovenlight app " + named + " isn't working right. Run status and read the app's logs, then find the problem and fix it. Here's what I see: ");
    document.getElementById("fix").hidden = false;
  } else {
    document.getElementById("broken").hidden = false;
  }
})();
