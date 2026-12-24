package io.terrakube.registry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPath;
import javax.xml.xpath.XPathFactory;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;

class BuildpackImageConfigTest {

    private static final String IMAGE_BASE =
            "/project/build/plugins/plugin[artifactId='spring-boot-maven-plugin']/configuration/image";

    @Test
    void registryImageUsesStandardBuilderWithUtf8LocaleDefault() throws Exception {
        Document registryPom = parsePom(Path.of("pom.xml"));
        Document executorPom = parsePom(Path.of("..", "executor", "pom.xml"));
        XPath xpath = XPathFactory.newInstance().newXPath();

        String registryBuilder = eval(xpath, registryPom, "/project/properties/buildpack.builder");
        String executorBuilder = eval(xpath, executorPom, "/project/properties/buildpack.builder");

        assertFalse(registryBuilder.contains("tiny"),
                "Registry builder must not be a tiny builder without UTF-8 locale data: " + registryBuilder);
        assertTrue(registryBuilder.contains(":"),
                "Registry builder must be pinned to a tag: " + registryBuilder);
        assertEquals(executorBuilder, registryBuilder,
                "Registry buildpack.builder should stay aligned with executor/pom.xml");

        assertEquals("${buildpack.builder}", eval(xpath, registryPom, IMAGE_BASE + "/builder"));
        assertEquals("C.UTF-8", eval(xpath, registryPom, IMAGE_BASE + "/env/BPE_DEFAULT_LC_ALL"));
        assertEquals("true", eval(xpath, registryPom, IMAGE_BASE + "/env/BP_OPENTELEMETRY_ENABLED"));
        assertEquals("25", eval(xpath, registryPom, IMAGE_BASE + "/env/BP_JVM_VERSION"));
        assertEquals("-XX:MaxDirectMemorySize=64M",
                eval(xpath, registryPom, IMAGE_BASE + "/env/BPE_PREPEND_JAVA_TOOL_OPTIONS"));
    }

    private static Document parsePom(Path pomPath) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(false);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        return factory.newDocumentBuilder().parse(pomPath.toFile());
    }

    private static String eval(XPath xpath, Document doc, String expression) throws Exception {
        return xpath.evaluate(expression, doc).trim();
    }
}
