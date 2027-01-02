"""Complete the module descriptors emitted by Quarkus 4.0 for this app."""

from pathlib import Path
import sys
from xml.etree import ElementTree as ET
from zipfile import ZipFile


NS = 'urn:jboss:module:3.0'
ET.register_namespace('', NS)


def tag(name):
    return f'{{{NS}}}{name}'


def element(parent, local_name, **attributes):
    for node in parent.findall(tag(local_name)):
        if attributes.items() <= node.attrib.items():
            return node
    return ET.SubElement(parent, tag(local_name), attributes)


def archive(modules, module):
    path, = (path for path in (modules / module).glob('*-patched.jar') if not path.is_symlink())
    return path


def patch(modules, module, dependencies=(), *, exports=(), uses=(), remove_packages=()):
    jar_path = archive(modules, module)
    with ZipFile(jar_path) as jar:
        descriptor = ET.fromstring(jar.read('module.xml'))
    if descriptor.get('name') != module:
        raise ValueError(f'{jar_path} does not describe {module}')

    packages = descriptor.find(tag('packages'))
    if packages is not None:
        for node in list(packages):
            if node.get('package') in remove_packages:
                packages.remove(node)
    for dependency in dependencies:
        element(element(descriptor, 'dependencies'), 'dependency', name=dependency).attrib.pop('optional', None)
    for dependency, package in exports:
        edge = element(element(descriptor, 'dependencies'), 'dependency', name=dependency)
        edge.attrib.pop('optional', None)
        element(edge, 'add-exports', name=package)
    for service in uses:
        element(element(descriptor, 'uses'), 'use', name=service)
    ET.indent(descriptor)
    ET.ElementTree(descriptor).write(jar_path.parent / 'module.xml', encoding='utf-8', xml_declaration=True)


def complete_image(image):
    modules = image / 'lib/quarkus'

    app_module = 'com.protek.booking.platform'
    patch(modules, app_module, remove_packages=['META-INF'])

    # The generated CDI classes and service discovery cross Maven dependency boundaries.
    patch(modules, 'io.agroal.api', ['io.quarkus.agroal'])
    patch(modules, 'io.smallrye.context.propagation', ['io.quarkus.smallrye.context.propagation'])
    # Fault tolerance loads the context-propagation controller through ServiceLoader.
    patch(modules, 'io.smallrye.faulttolerance', ['io.smallrye.faulttolerance.context.propagation'],
          uses=['io.smallrye.faulttolerance.internal.RequestContextControllerProvider'])
    patch(modules, 'org.flywaydb.flyway.core', [
        'io.quarkus.flyway', 'org.flywaydb.flyway.database.postgresql',
        'org.flywaydb.flyway.database.cockroachdb',
    ], uses=['org.flywaydb.core.extensibility.Plugin'])
    patch(modules, 'io.smallrye.mutiny.vertx.runtime', ['io.vertx.core'])
    patch(modules, 'org.jboss.narayana.jta', [
        'org.jboss.transaction.spi', 'jakarta.transaction', 'jakarta.annotation', 'jakarta.cdi', 'jakarta.inject',
        'jakarta.interceptor', 'jakarta.resource', 'org.reactivestreams', 'io.smallrye.reactive.converter.api',
        'org.jboss.logging',
    ])
    patch(modules, 'org.jboss.narayana.jts.integration', ['org.jboss.narayana.jta'])
    patch(modules, 'dev.langchain4j.core', [
        'dev.langchain4j.open.ai', 'io.quarkiverse.langchain4j.quarkus.langchain4j.openai',
        'dev.langchain4j.http.client', 'io.quarkiverse.langchain4j.quarkus.langchain4j.jaxrs.client',
    ], uses=[
        'dev.langchain4j.model.openai.spi.OpenAiChatModelBuilderFactory',
        'dev.langchain4j.http.client.HttpClientBuilderFactory',
    ])
    patch(modules, 'io.quarkiverse.langchain4j.quarkus.langchain4j.jaxrs.client', exports=[
        ('io.quarkus.resteasy.reactive.client', 'org.jboss.resteasy.reactive.client.impl'),
    ])

    # Firebase constructs Apache's asynchronous HTTP/2 transport on the first send.
    httpclient = 'org.apache.httpcomponents.client5.httpclient5'
    patch(modules, 'com.google.firebase.admin', exports=[
        (httpclient, 'org.apache.hc.client5.http.impl.async'),
        (httpclient, 'org.apache.hc.client5.http.impl.nio'),
        (httpclient, 'org.apache.hc.client5.http.impl.routing'),
    ])
    httpcore = 'org.apache.httpcomponents.core5.httpcore5'
    httpcore_h2 = f'{httpcore}.h2'
    patch(modules, httpclient, exports=[
        (httpcore, 'org.apache.hc.core5.http.impl'),
        (httpcore, 'org.apache.hc.core5.http.impl.io'),
        (httpcore, 'org.apache.hc.core5.http.impl.nio'),
        (httpcore, 'org.apache.hc.core5.http.impl.routing'),
        (httpcore_h2, 'org.apache.hc.core5.http2.impl.nio'),
    ])
    patch(modules, httpcore_h2, exports=[
        (httpcore, 'org.apache.hc.core5.http.impl'),
        (httpcore, 'org.apache.hc.core5.http.impl.bootstrap'),
        (httpcore, 'org.apache.hc.core5.http.impl.nio'),
        (httpcore, 'org.apache.hc.core5.http.impl.routing'),
    ])

    # SmallRye links a package to one loader. Keep the Kotlin extensions beside the Java API.
    kotlin_mutiny = 'io.smallrye.reactive.mutiny.kotlin'
    # Class tree-shaking can remove the split package or the whole Kotlin module.
    if (modules / kotlin_mutiny).is_dir():
        with ZipFile(archive(modules, kotlin_mutiny)) as kotlin:
            entries = sorted(entry for entry in kotlin.namelist()
                             if entry.endswith('.class') and entry.rpartition('/')[0] == 'io/smallrye/mutiny')
            if entries:
                patch(modules, kotlin_mutiny, remove_packages=['io.smallrye.mutiny'])
                patch(modules, 'io.smallrye.mutiny', ['kotlin.stdlib', 'kotlinx.coroutines.core', kotlin_mutiny])
                with ZipFile(modules / 'io.smallrye.mutiny' / 'mutiny-kotlin-package.jar', 'w') as split:
                    for entry in entries:
                        split.writestr(entry, kotlin.read(entry))

    # Vert.x finds these files in the working directory before trying its JAR URL resolver.
    with ZipFile(archive(modules, app_module)) as app:
        app.getinfo('META-INF/resources/css/app.css')
        app.extractall(image, (entry for entry in app.infolist()
                               if entry.filename.startswith('META-INF/resources/')))


if __name__ == '__main__':
    complete_image(Path(sys.argv[1]))
