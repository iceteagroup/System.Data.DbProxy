# Releasing DbProxy

One version number for everything; one workflow (`.github/workflows/release.yml`) that tests, builds and publishes.

## What a release publishes

| What | Where | Name |
|---|---|---|
| ADO.NET provider (desktop, mobile, browser) | nuget.org | `DbProxy-NT` (+ symbols `.snupkg`) |
| ASP.NET Core service (library) | nuget.org | `DbProxy-NT.Server` (+ symbols) |
| Node.js server (library + `dbproxy-server` command) | npmjs.com | `dbproxy-server` |
| Java server (library + standalone jar) | Maven Central | `com.iceteagroup:dbproxy-server` (classifier `standalone` for the jar) |
| Ready-to-run servers | GitHub Container Registry | `ghcr.io/iceteagroup/dbproxy-aspnet`, `dbproxy-node`, `dbproxy-java` (tags `<version>` and `preview`; linux/amd64 and linux/arm64) |
| Downloads | GitHub Release (marked pre-release) | ASP.NET Core server self-contained for Linux x64/arm64 and Windows x64, a portable build for any OS with the .NET 10 runtime (`dotnet DbProxy.Server.Host.dll`, also macOS), the Java standalone jar, the `.nupkg` and `.tgz` files |

The Java standalone jar and the `dbproxy-java` image do **not** contain MariaDB Connector/J (LGPL-2.1); MySQL/MariaDB
users add it themselves (docs/SERVER-JAVA.md). Maven users get it as a normal dependency from Maven Central.

## One-time setup

Do these once, after the repository has moved to `github.com/iceteagroup` and is public.

### GitHub (repository settings)

1. **Environment `release`** — Settings → Environments → New environment `release` → add yourself (and others) as
   *Required reviewers*. Publishing then waits for an approval click after all tests pass.
2. **Secrets** — Settings → Environments → `release` → Environment secrets: add the six secrets below.
3. **Private vulnerability reporting** — Settings → Code security → enable *Private vulnerability reporting* (used by
   SECURITY.md).

### nuget.org → `NUGET_API_KEY`

1. Sign in at nuget.org, create the organization **IceTeaGroup** (your account → Add new organization).
2. Account → API Keys → Create: owner *IceTeaGroup*, scope *Push new packages and package versions*, glob pattern
   `DbProxy-NT*`. Copy the key into the secret `NUGET_API_KEY`. nuget.org makes the owner of the key the owner of
   the packages (a package itself carries no owner), so the key must belong to **IceTeaGroup**, not to another
   account (for example wisej).
3. Reserve the prefix: ask nuget.org (Contact support → "ID prefix reservation") for `DbProxy-NT` owned by IceTeaGroup.
   Reserved packages get the verified check mark and nobody else can publish `DbProxy-NT.*`.

### npmjs.com → `NPM_TOKEN`

1. Create or use an npm account for the company (enable two-factor authentication).
2. Access Tokens → Generate New Token → *Granular*: permission *Read and write*, packages *All packages* for the first
   release (the package does not exist yet); after the first release, restrict it to `dbproxy-server`. Copy it into
   the secret `NPM_TOKEN`.
3. The first release creates the package `dbproxy-server` and publishes it with provenance (a link back to the
   GitHub workflow run that built it).

### Maven Central → `MAVEN_CENTRAL_USERNAME`, `MAVEN_CENTRAL_PASSWORD`, `MAVEN_GPG_PRIVATE_KEY`, `MAVEN_GPG_PASSPHRASE`

1. Sign in at central.sonatype.com → Namespaces → Add namespace `com.iceteagroup`. Central shows a verification key:
   add it as a DNS **TXT record** on `iceteagroup.com`, then press *Verify*.
2. Account → Generate User Token: its two parts go into `MAVEN_CENTRAL_USERNAME` and `MAVEN_CENTRAL_PASSWORD`.
3. A signing key (Central requires signed files):

   ```bash
   gpg --quick-generate-key "Ice Tea Group LLC <support@iceteagroup.com>" rsa4096 sign 3y
   gpg --list-secret-keys --keyid-format long                     # note the key id
   gpg --keyserver keyserver.ubuntu.com --send-keys <key id>       # Central checks signatures against public keyservers
   gpg --armor --export-secret-keys <key id>                       # → secret MAVEN_GPG_PRIVATE_KEY
   ```

   The passphrase you chose goes into `MAVEN_GPG_PASSPHRASE`. Keep a backup of the key outside GitHub.

### GitHub Container Registry

Nothing to create: the workflow logs in with its own token. After the **first** release, open each of the three
packages under github.com/orgs/iceteagroup/packages → Package settings → *Change visibility* → Public (new
organization packages start private), and check that the organization allows public packages.

## Releasing a version

1. **Set the version** in the three places (the workflow refuses to run when they differ):
   * `Directory.Build.props` → `<Version>`
   * `server/node/package.json` → `"version"`
   * `server/java/pom.xml` → `<version>` (`mvn -f server/java versions:set -DnewVersion=1.0.0-preview.2 -DgenerateBackupPoms=false`)

   Commit and push to `main`.
2. **Dry run (optional)** — Actions → Release → *Run workflow* with *publish* unticked: runs every test and builds
   every package; the files are attached to the run as the artifact `release-files`.
3. **Release** — tag the commit and push the tag:

   ```bash
   git tag v1.0.0-preview.1
   git push origin v1.0.0-preview.1
   ```

   The workflow runs all unit tests and the conformance suite against the three servers on PostgreSQL, SQL Server,
   MariaDB and SQLite, builds everything, then waits for an approval of the `release` environment and publishes.
4. **Finish Maven Central** — central.sonatype.com → Deployments → the new deployment → *Publish* (the workflow
   uploads and validates it but leaves the final step to a person).
5. **Check** — nuget.org shows new versions after validation (about 15–30 minutes); npm and the container images are
   immediate; Maven Central search can take hours.

If a step fails part-way, fix the cause and re-run the failed job: NuGet, npm, the images and the GitHub release skip
or overwrite what is already published; a failed Maven Central deployment should be dropped in the portal first.

Versions while in preview: `1.0.0-preview.N`. Container images are tagged with the version and `preview`; npm uses
the `latest` tag (all versions are previews for now), NuGet marks the packages as pre-release automatically.

## Not verified yet

* The workflow itself has not run: it was written outside GitHub. Every command in it was run here (database
  containers, unit tests, the three conformance runs, packing, the self-contained and portable builds, the version
  check), but expect the first run to need small fixes.
* Container images: the ASP.NET Core and Node.js images were built and passed the conformance suite on linux/amd64;
  the Java image was built and started; linux/arm64 images were not built here.
* Publishing to nuget.org, npm, Maven Central and ghcr.io (no credentials here, by design).
