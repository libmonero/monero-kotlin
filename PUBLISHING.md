# Publishing to Maven Central

One dependency line in an app instead of building the library yourself: that is
the goal. `publishToMavenLocal` already works for a local machine; this is the
path to the real repository.

## What the repository already has

- The `maven` publication with the POM metadata Central validates (name,
  description, license, developers, SCM)
- GPG signing of the publication, with the key read from the environment and
  never stored in the repository
- The `centralBundle` task, which builds the signed publication as the zip the
  Central Portal takes, with no publishing plugin beyond `maven-publish`
- The `publish.yml` workflow, which builds the bundle and uploads it through
  the Portal's upload API on a `v*` tag, from the repository secrets

## What the namespace owner does, once

1. Create an account at the [Central Portal](https://central.sonatype.com) and
   verify the namespace. For a GitHub organization this is
   `io.github.<organization>`, and the portal verifies it by checking a
   repository or the organization itself.
2. Generate a user token in the portal: Account → Generate User Token. That
   token is the `CENTRAL_TOKEN` secret.
3. Create a GPG signing key, upload the public key to a keyserver
   (`keyserver.ubuntu.com` is the one Central reads), and export the private
   key ASCII-armored: `gpg --export-secret-keys --armor <key id>`.
4. Add three repository secrets: `CENTRAL_TOKEN`, `SIGNING_KEY`,
   `SIGNING_PASSWORD`.

Then: tag a release (`v*`) and push the tag. The workflow signs and uploads,
and the release shows up in the portal's validation queue — the first release
of a namespace goes live after Central's check, which is usually minutes.

## Locally

```
./gradlew publishToMavenLocal   # what works today, no credentials needed
```

With the token and the key in the environment, `./gradlew publish` publishes
to Central from a machine too.
