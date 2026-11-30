# R2DBC Plugin for Apache Pekko Persistence

Pekko Persistence journal and snapshot 
store for SQL databases with RD2BC connectivity.

## Project status

Version 1.0.0 has been released. Any contributions are welcome. Please observe the [Code of Conduct](https://github.com/apache/pekko-persistence-r2dbc?tab=coc-ov-file#readme).

## Documentation

* [Current Apache Pekko Persistence R2DBC documentation](https://pekko.apache.org/docs/pekko-persistence-r2dbc/current/)

## Scala 2 optimizer

Scala 2 inlining is off by default for local development and ordinary CI because it can leave stale method
bodies during incremental compilation. Scala 3 builds are unchanged. The official nightly snapshot and signed release candidate builds keep the existing optimizer flags.

Use a clean build with `-Dpekko.scala2.optimizer=true` to build optimized jars locally or to reproduce an
optimized release. For binary verification, check out the exact release candidate tag and use the artifact
version from staging, without the RC suffix:

```sh
sbt -Dpekko.scala2.optimizer=true clean package
# Replace 2.0.0 with the staged artifact version.
sbt -Dpekko.scala2.optimizer=true 'set ThisBuild / version := "2.0.0"' '++2.13' clean reproducibleBuildsCheck
```

For a manual optimized release, pass the same option to the existing clean artifact build in the
[Pekko release process](https://github.com/apache/pekko-site/wiki/Pekko-Release-Process).
The existing `-Dpekko.no.inline` opt-out takes precedence.

## Community

There are several ways to interact with the Pekko community:

- [GitHub discussions](https://github.com/apache/pekko-persistence-r2dbc/discussions): for questions and general discussion.
- [Pekko dev mailing list](https://lists.apache.org/list.html?dev@pekko.apache.org): for Pekko development discussions.
- [Pekko users mailing list](https://lists.apache.org/list.html?users@pekko.apache.org): for Pekko user discussions.
- [GitHub issues](https://github.com/apache/pekko-persistence-r2dbc/issues): for bug reports and feature requests. Please search the existing issues before creating new ones. If you are unsure whether you have found a bug, consider asking in GitHub discussions or the mailing list first.

## License

Pekko Persistence RD2BC is Open Source and available under the Apache 2 License.
