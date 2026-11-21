// Greets the person by the name Tailscale gives your computer. The connector answers
// /__ovenlight/whoami itself; anywhere else, such as on 127.0.0.1, the page keeps
// "It works." A saved copy on the phone answers it too, as the connector did, with a
// `copy` object added, and then the first paragraph says the page is that copy.

const greeting = document.getElementById("greeting");
const where = document.getElementById("where");

fetch("/__ovenlight/whoami", { cache: "no-store" })
  .then((response) => (response.ok ? response.json() : null))
  .then((me) => {
    const name = typeof me?.user === "string" ? me.user.trim() : "";
    if (name) greeting.textContent = `Hi, ${name}. It works.`;
    if (typeof me?.copy === "object" && me.copy !== null) {
      where.textContent = "This is a saved copy. Your computer can't be reached right now, so Ovenlight opened the copy it saved on your phone.";
    }
  })
  .catch(() => {});
