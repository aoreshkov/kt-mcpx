# Security policy

## Supported versions

Only the latest minor version gets security fixes, as a patch release. Until 1.0, there are no
backports to older minors.

| Version | Supported |
|---|---|
| 0.2.x | yes |
| < 0.2 | no |

## Reporting a vulnerability

Report it privately through GitHub: the repository's **Security** tab, then **Report a vulnerability**
([direct link](https://github.com/aoreshkov/kt-mcpx/security/advisories/new)). Please don't open a
public issue, pull request or discussion for it.

Include what you can of:

- the affected module and version (`kt-mcpx-core`, `-ktor`, `-stdio`, `-tasks` or `-testing`), and the
  Kotlin SDK and Ktor versions;
- the transport (Streamable HTTP or stdio) and the requests that trigger it;
- what an attacker gains, and a minimal reproduction.

kt-mcpx has one maintainer, so these are aims rather than guarantees: an acknowledgement within 7 days,
and an assessment with a fix plan within 30 days. Fixes are released first, then disclosed in a GitHub
security advisory, with a CVE when one applies, crediting you unless you'd rather not be named.

### Scope

kt-mcpx's own code: the bridge, the Ktor route and its request selector, the stdio transport, the Tasks
extension and the testing kit. A vulnerability in the Kotlin SDK or Ktor themselves belongs with those projects. If you
can't tell which one it is, report it here and it will be passed on. `fixture-server` is a test
fixture that is never published, so it is out of scope.

## Verifying a release

Every jar, POM, Gradle module file and CycloneDX SBOM (`-cyclonedx.json`, listing what the module
brings onto a runtime classpath) released from CI has a build provenance attestation, which ties it to
the workflow run and commit that built it:

```shell
gh attestation verify kt-mcpx-core-X.Y.Z.jar --repo aoreshkov/kt-mcpx
```

Every file on Maven Central also has a PGP signature (`.asc`) next to it. The signing key's public
half is on `keyserver.ubuntu.com` and `keys.openpgp.org`.
