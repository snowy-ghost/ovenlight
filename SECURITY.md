# Security policy

## Reporting a vulnerability

Email team@snowyghost.com with what you found and how to reproduce it, or use GitHub's
private vulnerability reporting (Security tab, Report a vulnerability). Please don't open
a public issue for a vulnerability. You'll get a reply within a few days.

## Testing

Test only on installations and tailnets of your own, never on other people's data, devices
or apps, and give us reasonable time to fix a problem before you make it public. If you
work in good faith within those limits, we won't bring or support legal action against
you. We can't speak for Tailscale, Apple or Google, whose services have their own rules.

## Scope

In scope: the Ovenlight apps for iPhone and Android, the connector, the install scripts,
the Claude Code and Codex plugins and their skill, ovenlight.app, the downloads at
downloads.ovenlight.app, and Pilot Light's relay. Test the relay only with a subscription,
computers and phones of your own. There's no test account, so that means a subscription
you start yourself, in Ovenlight 1.1.0 or later. Never send it another
person's codes, tokens or push addresses, never try to read or change what isn't yours,
and keep your calls near what one person's computers and phones would make. Problems in
Tailscale's own software go to Tailscale.

Out of scope: denial of service and load testing, social engineering, and findings from
automated scanners without a working attack. Also out of scope: the limits the [threat
model](docs/security.md#threat-model) accepts, such as anything running as you on the
computer, and bugs in the apps people share through Ovenlight. A way past the connector's
or the phone app's checks to reach an app is in scope.

## Supported versions

The latest connector release and the current versions of the Ovenlight apps for iPhone
and Android.

## How fixes reach you

A connector fix comes as a new release, which the connector installs on its own. A security
fix skips the usual two-day wait. A connector up to 1.0.9 doesn't update itself: install a
newer release by hand once. `ovenlight doctor` fails on a release with a known security
problem, even with updates off. A build from source doesn't update itself: pull and run the
install script again for fixes. A fix to either phone app comes in an app update. The apps
and the connector come as is, without warranties, under sections 7 and 8 of the Apache
License 2.0. This page and docs/security.md describe how they're built to work, not a
guarantee.

[docs/security.md](docs/security.md) has the threat model, and what to do when something
goes wrong.
