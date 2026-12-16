# Releasing DbProxy

One version number for everything; one workflow ([`.github/workflows/publish.yml`](../.github/workflows/publish.yml), named publish.yml like the
nuget.org publishing workflow of every NT repository)
that tests, builds and publishes. Pull requests and pushes to `main` run [`ci.yml`](../.github/workflows/ci.yml) (unit
tests and the conformance suite against the three servers); the release workflow runs the same tests first.

## What a release publishes

| What | Where | Name |
|---|---|---|
| ADO.NET provider (desktop, mobile, browser) | nuget.org | `IceTeaGroup.DbProxy-NT` (+ symbols `.snupkg`) |
| ASP.NET Core service (library) | nuget.org | `IceTeaGroup.DbProxy-NT.Server` (+ symbols) |
| Node.js server (library + `dbproxy-server` command) | npmjs.com | `dbproxy-server` (with provenance) |
| Java server (library + standalone jar) | Maven Central | `com.iceteagroup:dbproxy-server` (classifier `standalone` for the jar) |
| Ready-to-run servers | GitHub Container Registry | `ghcr.io/iceteagroup/dbproxy-aspnet`, `dbproxy-node`, `dbproxy-java` (linux/amd64 and linux/arm64) |
| Downloads | GitHub Release | ASP.NET Core server self-contained for Linux x64/arm64 and Windows x64, a portable build for any OS with the .NET 10 runtime (`dotnet DbProxy.Server.Host.dll`, also macOS), the Java standalone jar, the `.nupkg` and `.tgz` files |

The Java standalone jar and the `dbproxy-java` image do **not** contain MariaDB Connector/J (LGPL-2.1); MySQL/MariaDB
users add it themselves (docs/SERVER-JAVA.md). Maven users get it as a normal dependency from Maven Central.

### Preview or release: decided by the version

| | `1.2.0-preview.3` (tag `v1.2.0-preview.3`) | `1.2.0` (tag `v1.2.0`) |
|---|---|---|
| nuget.org | pre-release (automatic for versions with a suffix) | stable |
| npmjs.com | dist-tag `preview` | dist-tag `latest` |
| Maven Central | version `1.2.0-preview.3` | version `1.2.0` |
| Container images | tags `1.2.0-preview.3`, `preview`, `latest` | tags `1.2.0`, `1.2`, `1`, `latest` |
| GitHub Release | marked pre-release | marked latest release |

npm always points `latest` at the first version ever published, so until the first stable release `latest` is the
first preview.

## Why forks cannot publish

* The workflow starts only on a pushed `v*` tag or a manual *Run workflow*; both need write access to this repository,
  and a ruleset limits `v*` tags to admins. A manual run publishes only when it is started on a `v*` tag with *Publish*
  ticked; on a branch it is always a dry run. A fork can run the workflow in its own copy, but it has none of the
  secrets, its token cannot write to `iceteagroup` packages, and the registries only accept the owners' credentials.
* The tag must match the version in the source and point at a commit on `main`.
* Pull requests (including from forks) run `ci.yml` with plain `pull_request`: read-only token, no secrets.
* Tests and builds run without secrets and hand over finished files. Each registry has its own small publish job in
  the `release` environment: it waits for a reviewer's approval, runs only for `v*` tags, does not check out or build
  anything, and receives only its own credential.
* nuget.org and npmjs.com use **trusted publishing** (the workflow's OIDC token is exchanged for a short-lived
  credential; nothing is stored). Maven Central has no trusted publishing: its token and signing key are secrets of the
  `release` environment, visible to the Maven publish job only.
* Every action is pinned to a full commit hash.

## One-time setup

### GitHub (repository and organization settings)

1. **Environment `release`** — Settings → Environments → New environment `release`:
   * *Required reviewers*: the people who may approve a release (one approval publishes everything). Leave *Prevent
     self-review* off while there is a single reviewer, otherwise nobody can approve.
   * *Deployment branches and tags* → *Selected branches and tags* → add the **tag** rule `v*` (and no branch).
   * *Environment secrets* and *variables*: see the registries below.
2. **Rulesets** — Settings → Rules → Rulesets:
   * Tag ruleset, target `v*`: restrict creations, updates and deletions; bypass list: *Repository admin* only.
   * Branch ruleset, target `main`: require a pull request and the CI status checks; block force pushes.
3. **Actions** — Settings → Actions → General:
   * *Fork pull request workflows from outside collaborators*: require approval for **all** outside collaborators.
   * *Workflow permissions*: *Read repository contents and packages permissions*; untick *Allow GitHub Actions to create
     and approve pull requests*.
4. **Organization** — require two-factor authentication for members; allow public packages
   (Organization settings → Packages).
5. **Private vulnerability reporting** — Settings → Code security → enable it (used by SECURITY.md).

### nuget.org → trusted publishing, variable `NUGET_USER`

1. Organization **IceTeaGroup** on nuget.org owns the packages (done).
2. Your account → *Trusted Publishing* → *Create*: package owner **IceTeaGroup**, repository owner `iceteagroup`,
   repository `System.Data.DbProxy`, workflow file `publish.yml`, environment `release`.
3. GitHub → environment `release` → *Environment variables*: `NUGET_USER` = the nuget.org **user name** (not the
   organization) that created the policy; it is shown in the address of your profile page
   (`nuget.org/profiles/<user name>`). It is not a secret.
4. Reserve the prefix: nuget.org → Contact support → "ID prefix reservation" for `IceTeaGroup` (applied for: every NT package is published under it).
   Reserved packages get the verified check mark and nobody else can publish `IceTeaGroup.*`.

No API key is stored anywhere.

### npmjs.com → trusted publishing (temporary secret `NPM_TOKEN` for the first release)

1. A company npm account with two-factor authentication; optionally a free organization `iceteagroup` so that more
   than one person can maintain the package and nobody else takes the `@iceteagroup` scope.
2. npm configures trusted publishing only on a package that exists, so the **first** release needs a token: Access
   Tokens → Generate New Token → *Granular*, permission *Read and write*, all packages, expiry **7 days**. Put it in
   environment `release` → *Environment secrets* → `NPM_TOKEN`.
3. After the first release: npmjs.com → `dbproxy-server` → Settings → *Trusted publisher* → GitHub Actions: organization
   `iceteagroup`, repository `System.Data.DbProxy`, workflow `publish.yml`, environment `release`. Then, on the same
   page, *Publishing access* → *Require two-factor authentication and disallow tokens*. Finally delete the secret
   `NPM_TOKEN` in GitHub and revoke the token on npmjs.com; later releases authenticate with OIDC only.

### Maven Central → secrets `MAVEN_CENTRAL_USERNAME`, `MAVEN_CENTRAL_PASSWORD`, `MAVEN_GPG_PRIVATE_KEY`, `MAVEN_GPG_PASSPHRASE`

1. Sign in at central.sonatype.com → Namespaces → Add namespace `com.iceteagroup`. Central shows a verification key:
   add it as a DNS **TXT record** on `iceteagroup.com`, then press *Verify*.
2. Account → Generate User Token: its two parts go into `MAVEN_CENTRAL_USERNAME` and `MAVEN_CENTRAL_PASSWORD`
   (environment `release` → *Environment secrets*).
3. A signing key used only for releases (Central requires signed files):

   ```bash
   gpg --quick-generate-key "Ice Tea Group LLC <support@iceteagroup.com>" rsa4096 sign 3y
   gpg --list-secret-keys --keyid-format long                     # note the key id
   gpg --keyserver keyserver.ubuntu.com --send-keys <key id>       # Central checks signatures against public keyservers
   gpg --armor --export-secret-keys <key id>                       # → secret MAVEN_GPG_PRIVATE_KEY
   ```

   The passphrase you chose goes into `MAVEN_GPG_PASSPHRASE`. Keep a backup of the key outside GitHub.

The workflow signs the files, uploads the bundle with automatic publishing and waits until Central has validated it
and started publishing. Nothing has to be pressed in the portal. A version on Maven Central can never be removed.

### GitHub Container Registry and GitHub Releases

Nothing to create: these jobs use the workflow's own token. After the **first** release, open each of the three
packages under github.com/orgs/iceteagroup/packages → Package settings → *Change visibility* → Public (new
organization packages start private) and check that each shows this repository as its source.

## Releasing a version

1. **Set the version** in the three places (the workflow refuses to run when they differ):
   * `Directory.Build.props` → `<Version>`
   * `server/node/package.json` → `"version"`
   * `server/java/pom.xml` → `<version>` (`mvn -f server/java versions:set -DnewVersion=1.0.0-preview.2 -DgenerateBackupPoms=false`)

   Merge it into `main`.
2. **Dry run (optional)** — Actions → Release → *Run workflow*: runs every test and every build and stops; nothing is
   published by a manual run. The built files are attached to the run.
3. **Release** — tag the commit on `main` and push the tag:

   ```bash
   git tag v1.0.0-preview.2
   git push origin v1.0.0-preview.2
   ```

   The workflow runs all unit tests and the conformance suite against the three servers on PostgreSQL, SQL Server,
   MariaDB and SQLite, builds everything, then the publish jobs wait for the `release` environment: open the run →
   *Review deployments* → tick `release` → *Approve and deploy*. That one approval releases the four publish jobs;
   the GitHub Release is created after they succeed.
4. **Check** — nuget.org shows new versions after validation (about 15–30 minutes); npm and the container images are
   immediate; Maven Central search can take hours.

If a publish job fails, fix the cause and re-run the failed job: NuGet and npm skip versions that are already there,
images are pushed again, and the GitHub Release job replaces its files. A failed Maven Central deployment should be
dropped in the portal before re-running.

## Releasing from main without pushing a tag

Actions → Release → *Run workflow* → **Use workflow from: `main`**, tick **Publish** (and the registries), *Run
workflow*. It publishes the version in the source from the head of `main`; the GitHub Release job then creates the
tag `v<version>` on that commit. The run refuses to publish when the tag already exists on another commit. This needs
two settings: environment `release` → *Deployment branches and tags* must also allow the branch `main`, and the `v*`
tag ruleset must list *GitHub Actions* in its bypass list (the tag is created with the workflow's own token).

## Publishing to some registries only

A tag push publishes everywhere. To publish a version to some registries only (for example everything except
nuget.org), or later to a registry that was left out:

1. Push the tag as usual. The run it starts waits for the `release` approval: press *Reject* (nothing is published).
2. Actions → Release → *Run workflow* → **Use workflow from: Tags → `v1.0.0-preview.2`**, tick **Publish**, untick the
   registries to leave out, *Run workflow*.
3. Approve the `release` environment as usual.

The same checks apply as for a tag push (the tag must match the version and be on `main`), and every test and build
runs again. The GitHub Release is created after the ticked registries succeed; with only *GitHub Release* ticked it
needs no approval, because it uses nothing but the repository's own token. Started on a branch, *Publish* is ignored
and the run is a dry run.

## Not verified yet

* The workflows have not run on GitHub yet. Run here: every unit test, the conformance suite for the three servers
  (SQLite, PostgreSQL 16 and SQL Server 2022; MariaDB could not be pulled in this environment), the version and tag
  checks, NuGet and npm packing, the self-contained/portable server builds (the Linux x64 build was started), the
  Maven bundle layout with signing and checksums (with a throwaway key), and the multi-platform OCI image export.
  Expect the first run to need small fixes.
* Not run here: the three Dockerfiles end to end (no access to Docker Hub or nuget.org from inside a container
  here), and the uploads themselves (no credentials here, by design).
