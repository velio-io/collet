# Application deployment

The application requires JDK 25 or newer. Java 25 is the new minimum supported
version, which is a compatibility break from previous releases. Build its preserved
uberjar filename from the repository root:

```shell
bb build collet-app
java \
  --add-opens=java.base/java.nio=ALL-UNNAMED \
  --add-opens=java.base/sun.nio.ch=ALL-UNNAMED \
  --enable-native-access=ALL-UNNAMED \
  -jar collet-app/target/collet.jar \
  -s collet-app/configs/sample-pipeline.edn \
  -c '{}'
```

`COLLET_DATA_DIR` is an environment variable, not a JVM system property. Its default is
`./.collet`; it contains `db/` for Datalevin metadata and `artifacts/` for
temporary run-owned handoff files. Set the parent directory in the environment
when another location is required:

```shell
COLLET_DATA_DIR=/var/lib/collet java \
  --add-opens=java.base/java.nio=ALL-UNNAMED \
  --add-opens=java.base/sun.nio.ch=ALL-UNNAMED \
  --enable-native-access=ALL-UNNAMED \
  -jar collet-app/target/collet.jar \
  -s collet-app/configs/sample-pipeline.edn \
  -c '{}'
```

The application library JAR can be installed independently with
`bb install collet-app`; the executable artifact remains
`collet-app/target/collet.jar` with main namespace `collet.main`.

## Upgrading Datalevin from 1.2.11 to 1.2.13

Existing databases open without a migration. Stop Collet and back up the entire
`COLLET_DATA_DIR` first, and keep the copy for rollback. To rehearse, start the
new build on a separate copy, check saved pipelines, drafts and run history,
then save a new pipeline version and confirm that it survives a restart.

[Datalevin 1.2.13](https://github.com/datalevin/datalevin/blob/1.2.13/CHANGELOG.md#1213-2026-12-16)
keeps the storage settings of existing databases. New databases use about 5%
more space in exchange for faster reads and writes. Collet's EDN and Parquet
artifact files are not affected.

## Java4Shell (CVE-2026-114938)

Java4Shell affects the HotSpot Base64 decoder on x86-64 systems with AVX-512
VBMI when an affected JVM decodes untrusted input. The Docker image built from
this source uses Temurin `25.0.5.1+2`. For the standalone JAR, install that build
or a later patched JDK and restart Collet. For older Collet releases on Java 21,
Temurin `21.0.13.1+2` is the first fixed build on that release line. Check the
runtime with `java -version` or `docker exec <container> java -version`.

### Temporary mitigation for existing AMD64 deployments

Until you can upgrade the affected JVM, append `-XX:-UseBASE64Intrinsics` to
the existing `JAVA_TOOL_OPTIONS` in the service environment and restart Collet.

For Docker, recreate the container with the updated environment and keep its
existing configuration and data mounts. If you set `JAVA_TOOL_OPTIONS` in the
shell that launches Docker, add this argument before the image name to preserve
its current value and append the workaround.

```shell
-e "JAVA_TOOL_OPTIONS=${JAVA_TOOL_OPTIONS:+${JAVA_TOOL_OPTIONS} }-XX:-UseBASE64Intrinsics"
```

[Eclipse Temurin advisory](https://adoptium.net/news/2026/11/temurin-november-2026-cspu-java4shell)

## Local Docker image

The Docker build context must be the repository root. The builder uses the Kmono
workspace and action sources to generate the Workbench catalogue. It prepares the
pinned development LLM SDK snapshot in the builder stage.

```shell
docker build --pull -f collet-app/Dockerfile -t collet .
docker run --rm collet java -version

docker run --rm \
  -v collet-data:/data/collet \
  -e COLLET_DATA_DIR=/data/collet \
  -e PIPELINE_SPEC='{:name :example :tasks []}' \
  -e PIPELINE_CONFIG='{}' \
  -p 8080:8080 \
  -m 500m \
  collet
```

The builder uses Clojure CLI with JDK 25 and the runtime image uses Java 25. The
runtime image preserves the existing JVM options, JMX agent on port 8080, `/tini`
entrypoint, environment variables, and startup command.

The application persists compiled pipeline revisions and run/task lifecycle
state under `COLLET_DATA_DIR`. Its `artifacts/` child holds temporary handoff for
active runs. The default parent is `./.collet`; mount it as shown above to retain
coordination state and active handoff across container replacement. Terminal
cleanup removes internal output files. Runtime configuration and secrets are not
persisted in either location; durable output belongs in an explicit file or S3
sink.

Docker is required for this workflow. The repository release command creates the app
package tag but never builds or pushes a registry image; image publication is a
separate, explicit operation from that tag.

## Multi-architecture image

Create and bootstrap a Docker Buildx builder once:

```shell
docker buildx create --name collet-builder
docker buildx use collet-builder
docker buildx inspect --bootstrap
```

After `bb release` creates an application package tag, authenticate to the target
registry and create a separate, clean, detached worktree of that exact tag. Use the
tag for the app version and revision. Run `bb workbench:prepare` there to resolve
the core and optional action versions from Kmono for the image's compatibility
manifest.

```shell
tag='io.velio/collet-app@0.2.8'
app_version=${tag##*@}
docker_worktree=$(mktemp -d)
git worktree add --detach "$docker_worktree" "$tag"
cd "$docker_worktree"
bb workbench:prepare
manifest=target/workbench-knowledge/collet/knowledge/compatibility.edn
core_version=$(bb -e '
  (println (get-in (clojure.edn/read-string (slurp (first *command-line-args*)))
                   [:packages "io.velio/collet-core" :version]))' "$manifest")
compatibility_versions=$(bb -e '
  (let [manifest (clojure.edn/read-string (slurp (first *command-line-args*)))
        actions (dissoc (:packages manifest) "io.velio/collet-core")]
    (prn (into (sorted-map)
               (map (fn [[coordinate {:keys [version]}]]
                      [(symbol coordinate) version]))
               actions)))' "$manifest")
revision=$(git rev-parse "$tag^{}")
image="velioio/collet:$app_version"

# Build one local platform first so its labels and embedded JAR can be checked.
docker buildx build --pull \
  -f collet-app/Dockerfile \
  --build-arg COLLET_CORE_VERSION="$core_version" \
  --build-arg COLLET_VERSION="$app_version" \
  --build-arg COLLET_REVISION="$revision" \
  --build-arg COLLET_COMPATIBILITY_VERSIONS="$compatibility_versions" \
  --tag "$image" \
  --platform linux/amd64 \
  --load .
docker run --rm -e PIPELINE_SPEC='{:name :release-check :tasks []}' \
  -e PIPELINE_CONFIG='{}' "$image"

# Only publish the multi-architecture image after local verification succeeds.
docker buildx build --pull \
  -f collet-app/Dockerfile \
  --build-arg COLLET_CORE_VERSION="$core_version" \
  --build-arg COLLET_VERSION="$app_version" \
  --build-arg COLLET_REVISION="$revision" \
  --build-arg COLLET_COMPATIBILITY_VERSIONS="$compatibility_versions" \
  --tag "$image" \
  --tag velioio/collet:latest \
  --platform linux/arm64,linux/amd64 \
  --push .
```

Repository release tasks never push Docker images. Docker publication remains an
explicit operation from the app package tag. Return to the original checkout before
running `git worktree remove "$docker_worktree"`. A Docker push failure does not
change Maven publication, the CLI GitHub release, or any package version tag.

## Packaged authoring knowledge

The JAR contains the browser, MCP endpoint, documentation, authoring schemas,
and all action descriptors. The build writes `collet/knowledge/compatibility.edn`
with each catalogue package's resolved version. Optional integration code is
still loaded explicitly; catalogue reads do not download or require it.

Docker's default compatibility versions are `0.0.0-local`. For release images,
pass `COLLET_COMPATIBILITY_VERSIONS` as an EDN map from every optional action
coordinate to its independently resolved version, alongside `COLLET_VERSION`
and `COLLET_CORE_VERSION`. A missing coordinate fails the build. These artifacts
must be available in the configured Maven repository; a local development
version requires installing the corresponding packages first.

`--ui --port 8081` starts Workbench and `/mcp` in the same JVM.
The listener remains loopback-only. In a container, access it from the same
network namespace (or through an explicitly configured loopback tunnel); Docker
port publishing alone does not expose a loopback-bound server.
