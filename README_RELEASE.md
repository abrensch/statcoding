Statcoding
==========

Releasing to Maven Central
--------------------------

The project is configured for the Sonatype Central Publisher Portal. Before the first release, verify the
`io.github.abrensch` namespace in the Portal and create a user token. Add the token to your Maven
`settings.xml` (do not commit it):

```xml
<servers>
  <server>
    <id>central</id>
    <username>YOUR_TOKEN_USERNAME</username>
    <password>YOUR_TOKEN_PASSWORD</password>
  </server>
</servers>
```

Configure a GPG key locally, then set the project version in `pom.xml` to a release version without
`-SNAPSHOT`. Run:

```sh
mvn -Pcentral-release clean deploy
```

The release profile creates source and Javadoc JARs, signs the artifacts, and uploads a deployment for
validation. Publishing is intentionally not automatic: review and publish the validated deployment in the
[Central Publisher Portal](https://central.sonatype.com/publishing/deployments).
