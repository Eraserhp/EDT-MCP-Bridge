import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** Removes wall-clock variation in Tycho 4 p2 metadata and ZIP envelopes. */
public class ReproducibleRepository {
    public static void main(String[] args) throws Exception {
        Path repository = Path.of(args[0]);
        Path archive = Path.of(args[1]);
        Instant timestamp = Instant.parse(args[2]);
        for (String name : new String[]{"content", "artifacts"}) {
            Path jar = repository.resolve(name + ".jar");
            byte[] original;
            try (ZipFile zip = new ZipFile(jar.toFile())) {
                var entry = zip.getEntry(name + ".xml");
                if (entry == null || zip.size() != 1) throw new IllegalStateException("Unexpected p2 metadata layout");
                try (var in = zip.getInputStream(entry)) { original = in.readAllBytes(); }
            }
            String xml = new String(original, StandardCharsets.UTF_8);
            var pattern = java.util.regex.Pattern.compile("(<property name='p2.timestamp' value=')[0-9]+('/>)");
            var matcher = pattern.matcher(xml);
            if (!matcher.find()) throw new IllegalStateException("Missing p2 timestamp");
            String stable = matcher.replaceAll(match -> java.util.regex.Matcher.quoteReplacement(
                match.group(1) + timestamp.toEpochMilli() + match.group(2)));
            writeZip(jar, Map.of(name + ".xml", canonicalXml(stable)), timestamp);
        }
        Map<String, byte[]> entries = new TreeMap<>();
        try (var paths = Files.walk(repository)) {
            for (Path path : paths.filter(Files::isRegularFile).sorted(Comparator.naturalOrder()).toList()) {
                entries.put(repository.relativize(path).toString().replace('\\', '/'), Files.readAllBytes(path));
            }
        }
        writeZip(archive, entries, timestamp);
    }
    private static byte[] canonicalXml(String xml) throws Exception {
        var factory = javax.xml.parsers.DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        var document = factory.newDocumentBuilder().parse(new java.io.ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
        order(document);
        return (serialize(document) + "\n").getBytes(StandardCharsets.UTF_8);
    }
    private static void order(org.w3c.dom.Node node) throws Exception {
        var elements = new java.util.ArrayList<org.w3c.dom.Node>();
        for (var child = node.getFirstChild(); child != null;) {
            var next = child.getNextSibling();
            if (child.getNodeType() == org.w3c.dom.Node.TEXT_NODE && child.getTextContent().isBlank()) node.removeChild(child);
            else { order(child); if (child.getNodeType() == org.w3c.dom.Node.ELEMENT_NODE) elements.add(child); }
            child = next;
        }
        // Only unordered p2 collections are sorted. Mapping and instruction order stays intact.
        if (java.util.Set.of("units", "properties", "provides", "requires", "artifacts").contains(node.getNodeName())) {
            var sorted = new TreeMap<String, org.w3c.dom.Node>();
            for (var element : elements) {
                String key = serialize(element);
                if (sorted.put(key, element) != null) throw new IllegalStateException("Duplicate p2 record");
            }
            for (var element : sorted.values()) node.appendChild(element);
        }
    }
    private static String serialize(org.w3c.dom.Node node) throws Exception {
        var transformer = javax.xml.transform.TransformerFactory.newInstance().newTransformer();
        transformer.setOutputProperty(javax.xml.transform.OutputKeys.ENCODING, "UTF-8");
        transformer.setOutputProperty(javax.xml.transform.OutputKeys.OMIT_XML_DECLARATION, node.getNodeType() == org.w3c.dom.Node.DOCUMENT_NODE ? "no" : "yes");
        var out = new java.io.StringWriter();
        transformer.transform(new javax.xml.transform.dom.DOMSource(node), new javax.xml.transform.stream.StreamResult(out));
        return out.toString();
    }
    private static void writeZip(Path target, Map<String, byte[]> entries, Instant timestamp) throws Exception {
        Path temp = Files.createTempFile(target.getParent(), ".reproducible-", ".zip");
        try {
            try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(temp))) {
                out.setLevel(9);
                for (var entry : new TreeMap<>(entries).entrySet()) {
                    ZipEntry zipped = new ZipEntry(entry.getKey());
                    zipped.setTimeLocal(timestamp.atOffset(ZoneOffset.UTC).toLocalDateTime());
                    out.putNextEntry(zipped); out.write(entry.getValue()); out.closeEntry();
                }
            }
            Files.move(temp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temp); }
    }
}
