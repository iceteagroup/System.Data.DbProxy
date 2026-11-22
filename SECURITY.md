# Security policy

## Reporting a vulnerability

Please report security issues privately, not in public issues or pull requests:

* through GitHub: the repository's **Security** tab → *Report a vulnerability*, or
* by e-mail to **support@iceteagroup.com**, with "DbProxy security" in the subject.

Include what you found, how to reproduce it, and the versions involved (client package, server and its version,
database). We will acknowledge the report, keep you informed, and credit you in the release notes if you wish.

## Supported versions

DbProxy is in preview: security fixes go into the latest preview release.

## Security model

What the service protects against and what it does not — it exposes the database login over HTTPS, like an open
database port — is described in [docs/SECURITY.md](docs/SECURITY.md), with a checklist for operators.
