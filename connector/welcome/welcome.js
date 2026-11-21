// Greets the person by the name Tailscale gives your computer. The connector answers
// /__ovenlight/whoami itself; anywhere else, such as on 127.0.0.1, the page keeps
// "It works."

const greeting = document.getElementById("greeting");

fetch("/__ovenlight/whoami", { cache: "no-store" })
  .then((response) => (response.ok ? response.json() : null))
  .then((me) => {
    const name = typeof me?.user === "string" ? me.user.trim() : "";
    if (name) greeting.textContent = `Hi, ${name}. It works.`;
  })
  .catch(() => {});
