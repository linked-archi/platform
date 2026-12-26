# Security

## Report a vulnerability

Please do not open a public issue. Report the vulnerability
[privately on GitHub](https://github.com/linked-archi/platform/security/advisories/new). Only the maintainers can read
the report, and they answer you there. Say which version or commit you looked at, what an attacker could do, and how to
repeat it.

Report it here also when it is in another part of the platform's image, such as the
[Workspace](https://github.com/linked-archi/workspace) or the [kernel](https://github.com/linked-archi/kernel).

## Which versions get fixes

Fixes go into the latest release only. [Releases and compatibility](docs/releases.md#fixes) says how to take it. Until
the first release, fixes go into the branch `main`.

## Parts that are not for production

- **The [starter](examples/starter/README.md) is for development.** Its passwords are written in its files, it signs
  people in over plain HTTP, and it listens on your computer only. An installation that people use needs passwords of
  its own and HTTPS.
- **The [upload prototype](docs/local-development.md) has no sign-in.** It listens on your computer only and is for test
  models.
