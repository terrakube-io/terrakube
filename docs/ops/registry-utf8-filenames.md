# Registry UTF-8 file names

The published registry image (`open-registry`) is built on the Paketo tiny builder (`paketobuildpacks/builder-noble-java-tiny:0.0.241`), which ships without OS locale data. Because no UTF-8 locale is available in the container, the JVM falls back to an ASCII file-name encoding (`sun.jnu.encoding`) and cloning a module repository that contains a non-ASCII file name fails (issue [#4148](https://github.com/terrakube-io/terrakube/issues/4148), still open for the registry; the executor already uses the standard Ubuntu Noble builder with `C.UTF-8`).

Setting `LC_ALL=C.UTF-8` at runtime on the published registry image is not enough on its own because the tiny run image has no locale data.

## Building a custom registry image

To handle non-ASCII file names in the registry, build a custom `open-registry` image with the standard Ubuntu Noble builder (`paketobuildpacks/ubuntu-noble-builder:0.0.245`, the same builder `executor/pom.xml` uses) and bake `BPE_DEFAULT_LC_ALL=C.UTF-8` into the image environment.

`spring-boot-maven-plugin` has no command-line property for `<image><env>` entries, so add `BPE_DEFAULT_LC_ALL` to `<image><env>` in `registry/pom.xml`:

```xml
<env>
    <BP_OPENTELEMETRY_ENABLED>true</BP_OPENTELEMETRY_ENABLED>
    <BP_JVM_VERSION>25</BP_JVM_VERSION>
    <BPE_DELIM_JAVA_TOOL_OPTIONS xml:space="preserve"> </BPE_DELIM_JAVA_TOOL_OPTIONS>
    <BPE_PREPEND_JAVA_TOOL_OPTIONS>-XX:MaxDirectMemorySize=64M</BPE_PREPEND_JAVA_TOOL_OPTIONS>
    <BPE_DEFAULT_LC_ALL>C.UTF-8</BPE_DEFAULT_LC_ALL>
</env>
```

Paketo's `BPE_DEFAULT_` prefix sets `LC_ALL=C.UTF-8` by default while still letting an explicit runtime `LC_ALL` override it.

Then build the registry image from the repository root, overriding `buildpack.builder` on the Maven command line:

```bash
mvn -pl registry -am package -B -Dmaven.test.skip=true \
  -Dbuildpack.builder=paketobuildpacks/ubuntu-noble-builder:0.0.245
```

This matches how the release workflows package the registry image and produces a local `open-registry:<version>` image that you can tag and push to your own container registry.

## Trade-offs

Using `paketobuildpacks/ubuntu-noble-builder:0.0.245` instead of the tiny builder produces a larger registry image because it includes the fuller Ubuntu Noble run image with locale data and standard system libraries. The published Terrakube registry image stays on the tiny builder to keep its footprint small for deployments that do not need non-ASCII module file names.
