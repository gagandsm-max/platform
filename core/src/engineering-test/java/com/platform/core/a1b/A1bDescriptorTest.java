package com.platform.core.a1b;

import org.junit.jupiter.api.Test;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import javax.xml.parsers.DocumentBuilderFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;

/** Fails closed when the engineering descriptor or a selected class drifts from its counterpart. */
class A1bDescriptorTest {
    private static final String POLL = "com/platform/core/sensorcontrol/pollgrant/";

    /** SHA-256 of each replaced main file as it was when its selected copy was made. */
    private static final Map<String, String> REPLACED = Map.of(
            "SensorPollGrantIssuer", "80b4974e70d192486b8a5f8da839f9330d69b0070a8e5ab6ab45da1934dd98cc",
            "SensorBoundPollGrantService", "871ee5d50d59a9202b556f493ed05ae2e2b3921bf704ff213f05421fb0b41721",
            "SensorBoundPollGrantConfiguration", "cfbd10e312060137f84e51dd17c95505fa976f4aea9b690b77cd504ecc5dfe96",
            "SensorPollExecutionService", "7b87a9d814bd006f52c233730d912fc9389106e6b6af0b89675664a3304ef64a",
            "SensorPollExecutionConfiguration", "d0131662f05ebc7a9d01b0afb2f123fd83494db41dd1285432bf6c188f577067");

    @Test
    void replacedMainFilesAreUnchangedAndEveryOneHasASelectedCopy() throws Exception {
        for (var entry : REPLACED.entrySet()) {
            byte[] main = Files.readAllBytes(Path.of("src/main/java", POLL + entry.getKey() + ".java"));
            assertEquals(entry.getValue(), HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(main)),
                    entry.getKey() + " changed in src/main: reconcile the selected copy, then update this pin");
            assertTrue(Files.isRegularFile(Path.of("src/engineering/selected-java", POLL + entry.getKey() + ".java")));
        }
        try (var files = Files.list(Path.of("src/engineering/selected-java", POLL))) {
            assertEquals(new TreeSet<>(REPLACED.keySet()), new TreeSet<>(files
                    .map(p -> p.getFileName().toString().replace(".java", "")).toList()));
        }
    }

    @Test
    void parentAndDependenciesEqualTheReleaseDescriptor() throws Exception {
        for (String section : List.of("parent", "dependencies")) {
            assertEquals(flatten(topLevel("pom.xml", section)), flatten(topLevel("engineering-build/pom.xml", section)),
                    section + " drifted from core/pom.xml");
        }
    }

    private static Element topLevel(String pom, String name) throws Exception {
        var root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(Path.of(pom).toFile())
                .getDocumentElement();
        for (Node n = root.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element e && e.getTagName().equals(name)) {
                return e;
            }
        }
        throw new AssertionError(pom + " has no " + name);
    }

    private static List<String> flatten(Element element) {
        var out = new ArrayList<String>();
        walk(element, "", out);
        return out;
    }

    private static void walk(Element element, String path, List<String> out) {
        String here = path + "/" + element.getTagName();
        boolean leaf = true;
        for (Node n = element.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element child) {
                leaf = false;
                walk(child, here, out);
            }
        }
        if (leaf) {
            out.add(here + "=" + element.getTextContent().trim());
        }
    }
}
