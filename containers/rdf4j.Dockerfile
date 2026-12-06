ARG TOMCAT_IMAGE
FROM ${TOMCAT_IMAGE}
ARG RDF4J_VERSION
ARG RDF4J_WAR_SHA256
RUN apt-get update \
    && apt-get install --yes --no-install-recommends curl ca-certificates \
    && rm -rf /var/lib/apt/lists/*
RUN curl --fail --location --retry 3 --output /tmp/rdf4j-server.war \
      "https://repo.maven.apache.org/maven2/org/eclipse/rdf4j/rdf4j-http-server/${RDF4J_VERSION}/rdf4j-http-server-${RDF4J_VERSION}.war" \
    && echo "${RDF4J_WAR_SHA256}  /tmp/rdf4j-server.war" | sha256sum --check --strict \
    && mkdir -p /usr/local/tomcat/webapps/rdf4j-server /var/rdf4j \
    && cd /usr/local/tomcat/webapps/rdf4j-server \
    && jar -xf /tmp/rdf4j-server.war \
    && rm /tmp/rdf4j-server.war \
    && groupadd --gid 10001 rdf4j \
    && useradd --uid 10001 --gid 10001 --no-create-home rdf4j \
    && chown -R 10001:10001 /var/rdf4j /usr/local/tomcat/logs /usr/local/tomcat/temp /usr/local/tomcat/work
COPY config/rdf4j-repository.ttl /opt/linked-archi/repository.ttl
COPY containers/start-rdf4j.sh /opt/linked-archi/start-rdf4j.sh
USER 10001:10001
ENV CATALINA_OPTS="-Xms128m -Xmx1024m -Dorg.eclipse.rdf4j.appdata.basedir=/var/rdf4j"
ENTRYPOINT ["sh", "/opt/linked-archi/start-rdf4j.sh"]
CMD ["catalina.sh", "run"]
