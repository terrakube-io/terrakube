package io.terrakube.executor;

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
    void executorImageUsesStandardBuilderWithUtf8LocaleDefault() throws Exception {
        Document executorPom = parsePom(Path.of("pom.xml"));
        XPath xpath = XPathFactory.newInstance().newXPath();

        String builder = eval(xpath, executorPom, "/project/properties/buildpack.builder");

        assertFalse(builder.contains("tiny"),
                "Executor builder must not be a tiny builder without UTF-8 locale data: " + builder);
        assertTrue(builder.contains(":"),
                "Executor builder must be pinned to a tag: " + builder);

        assertEquals("${buildpack.builder}", eval(xpath, executorPom, IMAGE_BASE + "/builder"));
        assertEquals("C.UTF-8", eval(xpath, executorPom, IMAGE_BASE + "/env/BPE_DEFAULT_LC_ALL"));
        assertEquals("true", eval(xpath, executorPom, IMAGE_BASE + "/env/BP_OPENTELEMETRY_ENABLED"));
        assertEquals("25", eval(xpath, executorPom, IMAGE_BASE + "/env/BP_JVM_VERSION"));
        assertEquals("-XX:MaxDirectMemorySize=64M",
                eval(xpath, executorPom, IMAGE_BASE + "/env/BPE_PREPEND_JAVA_TOOL_OPTIONS"));
        assertEquals("-XX:+DisableAttachMechanism",
                eval(xpath, executorPom, IMAGE_BASE + "/env/BPE_APPEND_JAVA_TOOL_OPTIONS"));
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
