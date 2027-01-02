# Stage 1 dependency licence scan

POC / NOT_CERTIFIED. Source: `main` `93cef1a2e796affe62cec035bc710431b894a5b0`, dependency inputs re-checked at `ea871eb5e9ebc7db5b74e9ec67c9f639504fd3dd` (the one change is `golang.org/x/crypto` in `sensor`, listed below). Not legal advice and not the release gate of `POC_03` section 3.

**Result:** no AGPL, SSPL, Business Source, Elastic or paid licence was found in what was scanned. The items that miss the permissive-only rule are in [Flagged](#flagged); read that section first.

## Method and limits

- `core`: `maven-dependency-plugin:list`, offline; licence = what each artifact POM, or its parent POM, declares. Code repackaged inside a jar is not analysed.
- `sensor`, `agent`: every module in `go.sum`; licence text read from the module cache. Linked modules taken from the build information inside the built binaries.
- `ui`: the `license` field of `package-lock.json`. `analytics`: package metadata inside the built image.
- Images: Trivy 0.77.0 licence scanner, offline. The `platform-*:dev` images were built between 1 and 10 December, before this `main`, so their OS package lists may differ from a new build.
- Build-only tools (Maven, Node, Go toolchain images) are not listed as shipped.

## core (Maven)

### Shipped: compile and runtime scope (84)

| Artifact | Version | Licence |
|---|---|---|
| ch.qos.logback:logback-classic | 1.5.8 | EPL-1.0 OR LGPL |
| ch.qos.logback:logback-core | 1.5.8 | EPL-1.0 OR LGPL |
| com.fasterxml.jackson.core:jackson-annotations | 2.17.2 | Apache-2.0 |
| com.fasterxml.jackson.core:jackson-core | 2.17.2 | Apache-2.0 |
| com.fasterxml.jackson.core:jackson-databind | 2.17.2 | Apache-2.0 |
| com.fasterxml.jackson.datatype:jackson-datatype-jdk8 | 2.17.2 | Apache-2.0 |
| com.fasterxml.jackson.datatype:jackson-datatype-jsr310 | 2.17.2 | Apache-2.0 |
| com.fasterxml.jackson.module:jackson-module-parameter-names | 2.17.2 | Apache-2.0 |
| com.github.luben:zstd-jni | 1.5.6-3 | BSD-2-Clause |
| com.github.stephenc.jcip:jcip-annotations | 1.0-1 | Apache-2.0 |
| com.nimbusds:nimbus-jose-jwt | 9.37.3 | Apache-2.0 |
| com.zaxxer:HikariCP | 5.1.0 | Apache-2.0 |
| io.lettuce:lettuce-core | 6.3.2.RELEASE | Apache-2.0 |
| io.micrometer:micrometer-commons | 1.13.4 | Apache-2.0 |
| io.micrometer:micrometer-core | 1.13.4 | Apache-2.0 |
| io.micrometer:micrometer-jakarta9 | 1.13.4 | Apache-2.0 |
| io.micrometer:micrometer-observation | 1.13.4 | Apache-2.0 |
| io.netty:netty-buffer | 4.1.113.Final | Apache-2.0 |
| io.netty:netty-codec | 4.1.113.Final | Apache-2.0 |
| io.netty:netty-common | 4.1.113.Final | Apache-2.0 |
| io.netty:netty-handler | 4.1.113.Final | Apache-2.0 |
| io.netty:netty-resolver | 4.1.113.Final | Apache-2.0 |
| io.netty:netty-transport | 4.1.113.Final | Apache-2.0 |
| io.netty:netty-transport-native-unix-common | 4.1.113.Final | Apache-2.0 |
| io.projectreactor:reactor-core | 3.6.10 | Apache-2.0 |
| jakarta.activation:jakarta.activation-api | 2.1.3 | BSD-3-Clause (EDL-1.0) |
| jakarta.annotation:jakarta.annotation-api | 2.1.1 | EPL-2.0 OR GPL-2.0 WITH Classpath exception |
| jakarta.xml.bind:jakarta.xml.bind-api | 4.0.2 | BSD-3-Clause (EDL-1.0) |
| net.logstash.logback:logstash-logback-encoder | 7.4 | Apache-2.0 OR MIT |
| org.apache.kafka:kafka-clients | 3.7.1 | Apache-2.0 |
| org.apache.logging.log4j:log4j-api | 2.23.1 | Apache-2.0 |
| org.apache.logging.log4j:log4j-to-slf4j | 2.23.1 | Apache-2.0 |
| org.apache.tomcat.embed:tomcat-embed-core | 10.1.30 | Apache-2.0 |
| org.apache.tomcat.embed:tomcat-embed-el | 10.1.30 | Apache-2.0 |
| org.apache.tomcat.embed:tomcat-embed-websocket | 10.1.30 | Apache-2.0 |
| org.checkerframework:checker-qual | 3.42.0 | MIT |
| org.hdrhistogram:HdrHistogram | 2.2.2 | CC0 (public domain) OR BSD-2-Clause |
| org.latencyutils:LatencyUtils | 2.0.3 | CC0 or BSD-2-Clause (upstream `LICENSE` at tag `LatencyUtils-2.0.3`; the POM and jar state none) |
| org.lz4:lz4-java | 1.8.0 | Apache-2.0 |
| org.postgresql:postgresql | 42.7.4 | BSD-2-Clause |
| org.reactivestreams:reactive-streams | 1.0.4 | MIT-0 |
| org.slf4j:jul-to-slf4j | 2.0.16 | MIT |
| org.slf4j:slf4j-api | 2.0.16 | MIT |
| org.springframework:spring-aop | 6.1.13 | Apache-2.0 |
| org.springframework:spring-beans | 6.1.13 | Apache-2.0 |
| org.springframework:spring-context | 6.1.13 | Apache-2.0 |
| org.springframework:spring-context-support | 6.1.13 | Apache-2.0 |
| org.springframework:spring-core | 6.1.13 | Apache-2.0 |
| org.springframework:spring-expression | 6.1.13 | Apache-2.0 |
| org.springframework:spring-jcl | 6.1.13 | Apache-2.0 |
| org.springframework:spring-jdbc | 6.1.13 | Apache-2.0 |
| org.springframework:spring-messaging | 6.1.13 | Apache-2.0 |
| org.springframework:spring-oxm | 6.1.13 | Apache-2.0 |
| org.springframework:spring-tx | 6.1.13 | Apache-2.0 |
| org.springframework:spring-web | 6.1.13 | Apache-2.0 |
| org.springframework:spring-webmvc | 6.1.13 | Apache-2.0 |
| org.springframework.boot:spring-boot | 3.3.4 | Apache-2.0 |
| org.springframework.boot:spring-boot-actuator | 3.3.4 | Apache-2.0 |
| org.springframework.boot:spring-boot-actuator-autoconfigure | 3.3.4 | Apache-2.0 |
| org.springframework.boot:spring-boot-autoconfigure | 3.3.4 | Apache-2.0 |
| org.springframework.boot:spring-boot-starter | 3.3.4 | Apache-2.0 |
| org.springframework.boot:spring-boot-starter-actuator | 3.3.4 | Apache-2.0 |
| org.springframework.boot:spring-boot-starter-data-redis | 3.3.4 | Apache-2.0 |
| org.springframework.boot:spring-boot-starter-jdbc | 3.3.4 | Apache-2.0 |
| org.springframework.boot:spring-boot-starter-json | 3.3.4 | Apache-2.0 |
| org.springframework.boot:spring-boot-starter-logging | 3.3.4 | Apache-2.0 |
| org.springframework.boot:spring-boot-starter-oauth2-resource-server | 3.3.4 | Apache-2.0 |
| org.springframework.boot:spring-boot-starter-security | 3.3.4 | Apache-2.0 |
| org.springframework.boot:spring-boot-starter-tomcat | 3.3.4 | Apache-2.0 |
| org.springframework.boot:spring-boot-starter-web | 3.3.4 | Apache-2.0 |
| org.springframework.data:spring-data-commons | 3.3.4 | Apache-2.0 |
| org.springframework.data:spring-data-keyvalue | 3.3.4 | Apache-2.0 |
| org.springframework.data:spring-data-redis | 3.3.4 | Apache-2.0 |
| org.springframework.kafka:spring-kafka | 3.2.4 | Apache-2.0 |
| org.springframework.retry:spring-retry | 2.0.9 | Apache-2.0 |
| org.springframework.security:spring-security-config | 6.3.3 | Apache-2.0 |
| org.springframework.security:spring-security-core | 6.3.3 | Apache-2.0 |
| org.springframework.security:spring-security-crypto | 6.3.3 | Apache-2.0 |
| org.springframework.security:spring-security-oauth2-core | 6.3.3 | Apache-2.0 |
| org.springframework.security:spring-security-oauth2-jose | 6.3.3 | Apache-2.0 |
| org.springframework.security:spring-security-oauth2-resource-server | 6.3.3 | Apache-2.0 |
| org.springframework.security:spring-security-web | 6.3.3 | Apache-2.0 |
| org.xerial.snappy:snappy-java | 1.1.10.5 | Apache-2.0 |
| org.yaml:snakeyaml | 2.2 | Apache-2.0 |

### Test scope only, not shipped (72)

| Artifact | Version | Licence |
|---|---|---|
| com.fasterxml.jackson.dataformat:jackson-dataformat-csv | 2.17.2 | Apache-2.0 |
| com.fasterxml.jackson.module:jackson-module-scala_2.13 | 2.17.2 | Apache-2.0 |
| com.github.ben-manes.caffeine:caffeine | 3.1.8 | Apache-2.0 |
| com.google.errorprone:error_prone_annotations | 2.21.1 | Apache-2.0 |
| com.jayway.jsonpath:json-path | 2.9.0 | Apache-2.0 |
| com.thoughtworks.paranamer:paranamer | 2.8 | BSD |
| com.typesafe.scala-logging:scala-logging_2.13 | 3.9.4 | Apache-2.0 |
| com.vaadin.external.google:android-json | 0.0.20131108.vaadin1 | Apache-2.0 |
| com.yammer.metrics:metrics-core | 2.2.0 | Apache-2.0 |
| commons-beanutils:commons-beanutils | 1.9.4 | Apache-2.0 |
| commons-cli:commons-cli | 1.4 | Apache-2.0 |
| commons-collections:commons-collections | 3.2.2 | Apache-2.0 |
| commons-digester:commons-digester | 2.1 | Apache-2.0 |
| commons-io:commons-io | 2.11.0 | Apache-2.0 |
| commons-validator:commons-validator | 1.7 | Apache-2.0 |
| io.dropwizard.metrics:metrics-core | 4.1.12.1 | Apache-2.0 |
| io.netty:netty-transport-classes-epoll | 4.1.113.Final | Apache-2.0 |
| io.netty:netty-transport-native-epoll | 4.1.113.Final | Apache-2.0 |
| net.bytebuddy:byte-buddy | 1.14.19 | Apache-2.0 |
| net.bytebuddy:byte-buddy-agent | 1.14.19 | Apache-2.0 |
| net.minidev:accessors-smart | 2.5.1 | Apache-2.0 |
| net.minidev:json-smart | 2.5.1 | Apache-2.0 |
| net.sf.jopt-simple:jopt-simple | 5.0.4 | MIT |
| net.sourceforge.argparse4j:argparse4j | 0.7.0 | MIT |
| org.apache.kafka:kafka-clients | 3.7.1 | Apache-2.0 |
| org.apache.kafka:kafka-group-coordinator | 3.7.1 | Apache-2.0 |
| org.apache.kafka:kafka-metadata | 3.7.1 | Apache-2.0 |
| org.apache.kafka:kafka-raft | 3.7.1 | Apache-2.0 |
| org.apache.kafka:kafka-server | 3.7.1 | Apache-2.0 |
| org.apache.kafka:kafka-server-common | 3.7.1 | Apache-2.0 |
| org.apache.kafka:kafka-server-common | 3.7.1 | Apache-2.0 |
| org.apache.kafka:kafka-storage | 3.7.1 | Apache-2.0 |
| org.apache.kafka:kafka-storage-api | 3.7.1 | Apache-2.0 |
| org.apache.kafka:kafka-streams | 3.7.1 | Apache-2.0 |
| org.apache.kafka:kafka-streams-test-utils | 3.7.1 | Apache-2.0 |
| org.apache.kafka:kafka-tools-api | 3.7.1 | Apache-2.0 |
| org.apache.kafka:kafka_2.13 | 3.7.1 | Apache-2.0 |
| org.apache.kafka:kafka_2.13 | 3.7.1 | Apache-2.0 |
| org.apache.yetus:audience-annotations | 0.12.0 | Apache-2.0 |
| org.apache.zookeeper:zookeeper | 3.8.4 | Apache-2.0 |
| org.apache.zookeeper:zookeeper-jute | 3.8.4 | Apache-2.0 |
| org.apiguardian:apiguardian-api | 1.1.2 | Apache-2.0 |
| org.assertj:assertj-core | 3.25.3 | Apache-2.0 |
| org.awaitility:awaitility | 4.2.2 | Apache-2.0 |
| org.bitbucket.b_c:jose4j | 0.9.4 | Apache-2.0 |
| org.hamcrest:hamcrest | 2.2 | BSD-3-Clause |
| org.junit.jupiter:junit-jupiter | 5.10.3 | EPL-2.0 |
| org.junit.jupiter:junit-jupiter-api | 5.10.3 | EPL-2.0 |
| org.junit.jupiter:junit-jupiter-engine | 5.10.3 | EPL-2.0 |
| org.junit.jupiter:junit-jupiter-params | 5.10.3 | EPL-2.0 |
| org.junit.platform:junit-platform-commons | 1.10.3 | EPL-2.0 |
| org.junit.platform:junit-platform-engine | 1.10.3 | EPL-2.0 |
| org.junit.platform:junit-platform-launcher | 1.10.3 | EPL-2.0 |
| org.mockito:mockito-core | 5.11.0 | MIT |
| org.mockito:mockito-junit-jupiter | 5.11.0 | MIT |
| org.objenesis:objenesis | 3.3 | Apache-2.0 |
| org.opentest4j:opentest4j | 1.3.0 | Apache-2.0 |
| org.ow2.asm:asm | 9.6 | BSD-3-Clause |
| org.pcollections:pcollections | 4.0.1 | MIT |
| org.rocksdb:rocksdbjni | 7.9.2 | Apache-2.0 OR GPL-2.0 |
| org.scala-lang:scala-library | 2.13.12 | Apache-2.0 |
| org.scala-lang:scala-reflect | 2.13.12 | Apache-2.0 |
| org.scala-lang.modules:scala-collection-compat_2.13 | 2.10.0 | Apache-2.0 |
| org.scala-lang.modules:scala-java8-compat_2.13 | 1.0.2 | Apache-2.0 |
| org.skyscreamer:jsonassert | 1.5.3 | Apache-2.0 |
| org.springframework:spring-test | 6.1.13 | Apache-2.0 |
| org.springframework.boot:spring-boot-starter-test | 3.3.4 | Apache-2.0 |
| org.springframework.boot:spring-boot-test | 3.3.4 | Apache-2.0 |
| org.springframework.boot:spring-boot-test-autoconfigure | 3.3.4 | Apache-2.0 |
| org.springframework.kafka:spring-kafka-test | 3.2.4 | Apache-2.0 |
| org.springframework.security:spring-security-test | 6.3.3 | Apache-2.0 |
| org.xmlunit:xmlunit-core | 2.9.1 | Apache-2.0 |

## sensor and agent (Go)

| Module | Version | Licence | Used by | In the shipped binary |
|---|---|---|---|---|
| github.com/gosnmp/gosnmp | v1.44.0 | BSD-3-Clause | sensor | yes |
| golang.org/x/crypto | v0.55.0 | BSD-3-Clause | sensor | yes |
| golang.org/x/net | v0.58.0 | BSD-3-Clause | sensor | yes |
| golang.org/x/sys | v0.47.0 | BSD-3-Clause | sensor | yes |
| github.com/cilium/ebpf (vendored in agent/third_party) | v0.22.0 | MIT | agent | yes |
| golang.org/x/sys | v0.43.0 | BSD-3-Clause | agent | yes |
| Go standard library and runtime | `go.mod`: sensor 1.26.0, agent 1.27.0 | BSD-3-Clause | sensor, agent | yes |
| github.com/davecgh/go-spew | v1.1.1 | ISC | sensor | no |
| github.com/pmezard/go-difflib | v1.0.0 | BSD-2-Clause | sensor | no |
| github.com/stretchr/testify | v1.11.1 | MIT | sensor | no |
| gopkg.in/yaml.v3 | v3.0.1 | Apache-2.0 and MIT | sensor | no |
| github.com/go-quicktest/qt | v1.101.1-0.20240301121107-c6c8733fa1e6 | MIT | agent | no |
| github.com/google/go-cmp | v0.7.0 | BSD-3-Clause | agent | no |
| github.com/josharian/native | v1.1.0 | MIT (GitHub licence API at tag) | agent | no |
| github.com/jsimonetti/rtnetlink/v2 | v2.0.1 | MIT | agent | no |
| github.com/kr/pretty | v0.3.1 | MIT (GitHub licence API at tag) | agent | no |
| github.com/kr/text | v0.2.0 | MIT (GitHub licence API at tag) | agent | no |
| github.com/mdlayher/netlink | v1.7.2 | MIT | agent | no |
| github.com/mdlayher/socket | v0.5.1 | MIT | agent | no |
| github.com/rogpeppe/go-internal | v1.14.1 | BSD-3-Clause | agent | no |
| golang.org/x/net | v0.48.0 | BSD-3-Clause | agent | no |
| golang.org/x/sync | v0.20.0 | BSD-3-Clause | agent | no |

Our own eBPF program, `agent/linux/ebpf/bpf/process_net.bpf.c`, is GPL; see flagged item 1. Its `bpf_*.h` helper headers are `LGPL-2.1 OR BSD-2-Clause` (we take BSD-2-Clause). `headers/types.h` is MIT, synthetic test-only and no longer included. `headers/vmlinux.h` is committed, generated from kernel BTF, and carries no licence notice: **UNRESOLVED**.

## ui (npm)

| Package | Version | Licence | Shipped |
|---|---|---|---|
| js-tokens | 4.0.0 | MIT | yes |
| loose-envify | 1.4.0 | MIT | yes |
| react | 18.3.1 | MIT | yes |
| react-dom | 18.3.1 | MIT | yes |
| scheduler | 0.23.2 | MIT | yes |
| @babel/code-frame | 7.29.7 | MIT | no (build only) |
| @babel/compat-data | 7.29.7 | MIT | no (build only) |
| @babel/core | 7.29.7 | MIT | no (build only) |
| @babel/generator | 7.29.8 | MIT | no (build only) |
| @babel/helper-compilation-targets | 7.29.7 | MIT | no (build only) |
| @babel/helper-globals | 7.29.7 | MIT | no (build only) |
| @babel/helper-module-imports | 7.29.7 | MIT | no (build only) |
| @babel/helper-module-transforms | 7.29.7 | MIT | no (build only) |
| @babel/helper-plugin-utils | 7.29.7 | MIT | no (build only) |
| @babel/helper-string-parser | 7.29.7 | MIT | no (build only) |
| @babel/helper-validator-identifier | 7.29.7 | MIT | no (build only) |
| @babel/helper-validator-option | 7.29.7 | MIT | no (build only) |
| @babel/helpers | 7.29.7 | MIT | no (build only) |
| @babel/parser | 7.29.8 | MIT | no (build only) |
| @babel/plugin-transform-react-jsx-self | 7.29.7 | MIT | no (build only) |
| @babel/plugin-transform-react-jsx-source | 7.29.7 | MIT | no (build only) |
| @babel/template | 7.29.7 | MIT | no (build only) |
| @babel/traverse | 7.29.8 | MIT | no (build only) |
| @babel/types | 7.29.8 | MIT | no (build only) |
| @esbuild/aix-ppc64 | 0.21.5 | MIT | no (build only) |
| @esbuild/android-arm | 0.21.5 | MIT | no (build only) |
| @esbuild/android-arm64 | 0.21.5 | MIT | no (build only) |
| @esbuild/android-x64 | 0.21.5 | MIT | no (build only) |
| @esbuild/darwin-arm64 | 0.21.5 | MIT | no (build only) |
| @esbuild/darwin-x64 | 0.21.5 | MIT | no (build only) |
| @esbuild/freebsd-arm64 | 0.21.5 | MIT | no (build only) |
| @esbuild/freebsd-x64 | 0.21.5 | MIT | no (build only) |
| @esbuild/linux-arm | 0.21.5 | MIT | no (build only) |
| @esbuild/linux-arm64 | 0.21.5 | MIT | no (build only) |
| @esbuild/linux-ia32 | 0.21.5 | MIT | no (build only) |
| @esbuild/linux-loong64 | 0.21.5 | MIT | no (build only) |
| @esbuild/linux-mips64el | 0.21.5 | MIT | no (build only) |
| @esbuild/linux-ppc64 | 0.21.5 | MIT | no (build only) |
| @esbuild/linux-riscv64 | 0.21.5 | MIT | no (build only) |
| @esbuild/linux-s390x | 0.21.5 | MIT | no (build only) |
| @esbuild/linux-x64 | 0.21.5 | MIT | no (build only) |
| @esbuild/netbsd-x64 | 0.21.5 | MIT | no (build only) |
| @esbuild/openbsd-x64 | 0.21.5 | MIT | no (build only) |
| @esbuild/sunos-x64 | 0.21.5 | MIT | no (build only) |
| @esbuild/win32-arm64 | 0.21.5 | MIT | no (build only) |
| @esbuild/win32-ia32 | 0.21.5 | MIT | no (build only) |
| @esbuild/win32-x64 | 0.21.5 | MIT | no (build only) |
| @jridgewell/gen-mapping | 0.3.13 | MIT | no (build only) |
| @jridgewell/remapping | 2.3.5 | MIT | no (build only) |
| @jridgewell/resolve-uri | 3.1.2 | MIT | no (build only) |
| @jridgewell/sourcemap-codec | 1.6.0 | MIT | no (build only) |
| @jridgewell/trace-mapping | 0.3.31 | MIT | no (build only) |
| @napi-rs/lzma-linux-x64-gnu | 1.5.1 | MIT | no (build only) |
| @rolldown/pluginutils | 1.0.0-beta.27 | MIT | no (build only) |
| @rollup/rollup-android-arm-eabi | 4.63.1 | MIT | no (build only) |
| @rollup/rollup-android-arm64 | 4.63.1 | MIT | no (build only) |
| @rollup/rollup-darwin-arm64 | 4.63.1 | MIT | no (build only) |
| @rollup/rollup-darwin-x64 | 4.63.1 | MIT | no (build only) |
| @rollup/rollup-freebsd-arm64 | 4.63.1 | MIT | no (build only) |
| @rollup/rollup-freebsd-x64 | 4.63.1 | MIT | no (build only) |
| @rollup/rollup-linux-arm-gnueabihf | 4.63.1 | MIT | no (build only) |
| @rollup/rollup-linux-arm-musleabihf | 4.63.1 | MIT | no (build only) |
| @rollup/rollup-linux-arm64-gnu | 4.63.1 | MIT | no (build only) |
| @rollup/rollup-linux-arm64-musl | 4.63.1 | MIT | no (build only) |
| @rollup/rollup-linux-loong64-gnu | 4.63.1 | MIT | no (build only) |
| @rollup/rollup-linux-loong64-musl | 4.63.1 | MIT | no (build only) |
| @rollup/rollup-linux-ppc64-gnu | 4.63.1 | MIT | no (build only) |
| @rollup/rollup-linux-ppc64-musl | 4.63.1 | MIT | no (build only) |
| @rollup/rollup-linux-riscv64-gnu | 4.63.1 | MIT | no (build only) |
| @rollup/rollup-linux-riscv64-musl | 4.63.1 | MIT | no (build only) |
| @rollup/rollup-linux-s390x-gnu | 4.63.1 | MIT | no (build only) |
| @rollup/rollup-linux-x64-gnu | 4.63.1 | MIT | no (build only) |
| @rollup/rollup-linux-x64-musl | 4.63.1 | MIT | no (build only) |
| @rollup/rollup-openbsd-x64 | 4.63.1 | MIT | no (build only) |
| @rollup/rollup-openharmony-arm64 | 4.63.1 | MIT | no (build only) |
| @rollup/rollup-win32-arm64-msvc | 4.63.1 | MIT | no (build only) |
| @rollup/rollup-win32-ia32-msvc | 4.63.1 | MIT | no (build only) |
| @rollup/rollup-win32-x64-gnu | 4.63.1 | MIT | no (build only) |
| @rollup/rollup-win32-x64-msvc | 4.63.1 | MIT | no (build only) |
| @types/babel__core | 7.20.5 | MIT | no (build only) |
| @types/babel__generator | 7.27.0 | MIT | no (build only) |
| @types/babel__template | 7.4.4 | MIT | no (build only) |
| @types/babel__traverse | 7.28.0 | MIT | no (build only) |
| @types/estree | 1.0.9 | MIT | no (build only) |
| @types/prop-types | 15.7.15 | MIT | no (build only) |
| @types/react | 18.3.31 | MIT | no (build only) |
| @types/react-dom | 18.3.7 | MIT | no (build only) |
| @vitejs/plugin-react | 4.7.0 | MIT | no (build only) |
| baseline-browser-mapping | 2.11.21 | Apache-2.0 | no (build only) |
| browserslist | 4.28.9 | MIT | no (build only) |
| caniuse-lite | 1.0.30001810 | CC-BY-4.0 | no (build only) |
| convert-source-map | 2.0.0 | MIT | no (build only) |
| csstype | 3.2.3 | MIT | no (build only) |
| debug | 4.4.3 | MIT | no (build only) |
| electron-to-chromium | 1.5.422 | ISC | no (build only) |
| esbuild | 0.21.5 | MIT | no (build only) |
| escalade | 3.2.0 | MIT | no (build only) |
| fsevents | 2.3.3 | MIT | no (build only) |
| gensync | 1.0.0-beta.2 | MIT | no (build only) |
| jsesc | 3.1.0 | MIT | no (build only) |
| json5 | 2.2.3 | MIT | no (build only) |
| lru-cache | 5.1.1 | ISC | no (build only) |
| ms | 2.1.3 | MIT | no (build only) |
| nanoid | 3.3.18 | MIT | no (build only) |
| node-releases | 2.0.54 | MIT | no (build only) |
| picocolors | 1.1.1 | ISC | no (build only) |
| postcss | 8.5.28 | MIT | no (build only) |
| react-refresh | 0.17.0 | MIT | no (build only) |
| rollup | 4.63.1 | MIT | no (build only) |
| semver | 6.3.1 | ISC | no (build only) |
| source-map-js | 1.2.1 | BSD-3-Clause | no (build only) |
| typescript | 5.9.3 | Apache-2.0 | no (build only) |
| update-browserslist-db | 1.3.2 | MIT | no (build only) |
| vite | 5.4.21 | MIT | no (build only) |
| yallist | 3.1.1 | ISC | no (build only) |

## analytics (pip)

| Package | Version | Licence |
|---|---|---|
| numpy | 2.1.1 | BSD-3-Clause |
| polars | 1.8.2 | MIT |
| pip (in the base image) | 25.0.1 | MIT |
| CPython (base image) | 3.12.15 | PSF-2.0 |

## Container images in compose.yaml

| Image | Main component and licence | Base | OS packages | With a GPL text | LGPL only |
|---|---|---|---|---|---|
| platform-core:dev | our jar; Eclipse Temurin 21 JRE (GPL-2.0 WITH Classpath exception) | alpine 3.24.1 | 78 | 36 | 7 |
| platform-ui:dev | our files; nginx 1.27.5 (BSD-2-Clause) | alpine 3.21.3 | 68 | 16 | 2 |
| platform-sensor:dev | our binary (also sensor-infra, sensor-net-02) | alpine 3.20.10 | 25 | 11 | 0 |
| platform-analytics:dev | our code; CPython (PSF-2.0) | debian 13.7 | 105 | 91 | 2 |
| clickhouse/clickhouse-server:24.8-alpine | ClickHouse 24.8 (Apache-2.0; bundles LGPL libraries) | alpine 3.21.3 | 20 | 10 | 0 |
| apache/kafka:3.8.0 | Apache Kafka (Apache-2.0); Temurin JRE (GPL-2.0 WITH Classpath exception) | alpine 3.20.2 | 42 | 14 | 3 |
| postgres:16-alpine | PostgreSQL 16 (PostgreSQL Licence; upstream COPYRIGHT at tag) | alpine 3.24.1 | 44 | 20 | 0 |
| valkey/valkey:7.2-alpine | Valkey 7.2 (BSD-3-Clause; upstream COPYING at tag) | alpine 3.24.1 | 23 | 12 | 0 |

`core-standby` uses the `core` image; `clickhouse-migrate` uses the ClickHouse image.

### OS packages with a GPL text, per image

- **core**: acl-libs, alpine-baselayout, alpine-baselayout-data, apk-tools, busybox, busybox-binsh, coreutils, coreutils-env, coreutils-fmt, coreutils-sha512sum, freetype, gdbm, gmp, gnupg, gnupg-dirmngr, gnupg-gpgconf, gnupg-keyboxd, gnupg-utils, gnupg-wks-client, gpg, gpg-agent, gpg-wks-server, gpgsm, gpgv, libapk, libgcrypt, libgpg-error, libidn2, libksba, libunistring, musl-utils, nettle, pinentry, scanelf, ssl_client, zstd-libs.
- **ui**: alpine-baselayout, alpine-baselayout-data, apk-tools, busybox, busybox-binsh, freetype, gettext-envsubst, libgcrypt, libgpg-error, libidn2, libunistring, musl-utils, scanelf, ssl_client, xz-libs, zstd-libs.
- **sensor**: alpine-baselayout, alpine-baselayout-data, apk-tools, busybox, busybox-binsh, libidn2, libunistring, musl-utils, scanelf, ssl_client, zstd-libs.
- **analytics**: 91 Debian packages, the standard Debian base (bash, coreutils, dpkg, apt, libc6 and so on).
- **clickhouse**: alpine-baselayout, alpine-baselayout-data, apk-tools, bash, busybox, busybox-binsh, musl-utils, readline, scanelf, ssl_client.
- **kafka**: alpine-baselayout, alpine-baselayout-data, apk-tools, bash, busybox, busybox-binsh, freetype, libproc2, musl-obstack, musl-utils, procps-ng, readline, scanelf, ssl_client.
- **postgres**: alpine-baselayout, alpine-baselayout-data, apk-tools, bash, busybox, busybox-binsh, gdbm, keyutils-libs, libapk, libcom_err, libgcc, libstdc++, lz4-libs, musl-utils, readline, scanelf, ssl_client, xz-libs, zstd, zstd-libs.
- **valkey**: alpine-baselayout, alpine-baselayout-data, apk-tools, busybox, busybox-binsh, libapk, libcap-ng, libgcc, musl-utils, scanelf, setpriv, ssl_client.

Many packages list several licences; a GPL text being present does not mean every file is GPL.

## Flagged

| # | Item | Licence | Where used | Linked into what we ship? | Replacement or decision |
|---|---|---|---|---|---|
| 1 | Our eBPF program `process_net.bpf.c` | SPDX says `GPL-2.0-only WITH Linux-syscall-note`; declares `"GPL"` to the kernel | Linux agent | Yes: the object is embedded in the agent binary (`agent/linux/ebpf/object.go`) | It is our own file, so the owner can relicense it as `GPL-2.0-only OR BSD-2-Clause` and declare `"Dual BSD/GPL"`, which the kernel treats as GPL-compatible. The object and its manifest must be rebuilt. **Not allowed as it stands**: GPL built into our binary (Lead Note 49 R5). The licence of the generated `vmlinux.h` is **UNRESOLVED**. |
| 2 | logback-classic, logback-core 1.5.8 | EPL-1.0 OR LGPL-2.1 | `core` logging | Yes, in the jar | Log4j2 (Apache-2.0) with its JSON template layout, replacing `logback-spring.xml` and logstash-logback-encoder. Not tried. |
| 3 | jakarta.annotation-api 2.1.1 | EPL-2.0 OR GPL-2.0 with Classpath exception | `core`, pulled in by Spring | Yes, in the jar | Our code does not import it. A Maven exclusion may be enough. Not tried. |
| 4 | Eclipse Temurin JRE 21 (OpenJDK) | GPL-2.0 WITH Classpath exception | `core` runtime; Kafka image | Runtime under our jar; the exception keeps GPL off our code | No permissive Java runtime exists. Founder decision needed (`POC_03` section 3, GPL in base images); recommendation: accept as a runtime platform. |
| 5 | Linux base-image packages (busybox, apk-tools, bash, coreutils, Debian base and others) | GPL-2.0, GPL-3.0, LGPL | every container image | Not linked into our code; shipped if we ship the images | Master already says production Core, Sensor and Agent are native `.deb`/`.rpm`: then the customer's operating system supplies these. If images ship: `scratch` for the static Sensor, a smaller base for `core` (drops gnupg and coreutils). **Allowed** (Lead Note 49 R5: base-image userland is a separate, aggregated work, not linked into our code). `POC_03` section 3 still asks for these to be listed with their boundary and a Founder decision; R5 is recorded as derived from the Founder's no-fees rule. |
| 6 | Libraries inside ClickHouse (lemmagen-c, libgsasl, libssh, mariadb-connector-c, numactl, unixodbc, xz, sysroot), as its `system.licenses` table lists them | LGPL | ClickHouse server | No: separate server reached over the network | No permissive build of this server is known to me. Use it unmodified as a separate process. Founder decision needed (`POC_03` section 3). |
| 7 | CPython | PSF-2.0 (permissive, not one of the four named licences) | `analytics` | Runtime | Accept as equivalent permissive. |
| 8 | ca-certificates | MPL-2.0 (data file) | images | Not linked | Accept, or use the operating system bundle. |

**Unknown:** no dependency in the tables is left without a licence; three test-only Go modules were not in a local cache and were checked through the GitHub licence API. **UNRESOLVED:** the licence of the generated `vmlinux.h` used to build the eBPF object (item 1) has not been verified. Under `POC_03` section 2 an unknown licence is HOLD.

**Outside the shipped product:** JUnit (EPL-2.0) and rocksdbjni (Apache-2.0 OR GPL-2.0) are test scope; caniuse-lite (CC-BY-4.0) is build only.
