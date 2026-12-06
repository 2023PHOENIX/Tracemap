package io.tracemap.analyzer.sql;

import io.tracemap.analyzer.model.FactModels.MyBatisMapperFact;
import io.tracemap.analyzer.model.FactModels.MyBatisStatementFact;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

/**
 * Parses MyBatis XML mapper files and extracts namespace, statement IDs, flattened SQL, and table names.
 */
public class MyBatisXmlExtractor {
    private static final Set<String> STMT_TAGS = Set.of("select", "insert", "update", "delete");
    private final SqlExtractor sqlExtractor = new SqlExtractor();

    public MyBatisMapperFact parse(Path xmlFile) {
        try (InputStream is = Files.newInputStream(xmlFile)) {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            // Disable external DTD loading for offline/security safety
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", false);
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            Document doc = factory.newDocumentBuilder().parse(is);
            Element root = doc.getDocumentElement();
            if (root == null || !"mapper".equals(root.getTagName())) {
                return null;
            }
            String namespace = root.getAttribute("namespace");
            if (namespace == null || namespace.isBlank()) return null;

            MyBatisMapperFact mapper = new MyBatisMapperFact();
            mapper.namespace = namespace.trim();

            NodeList children = root.getChildNodes();
            for (int i = 0; i < children.getLength(); i++) {
                Node node = children.item(i);
                if (node instanceof Element el && STMT_TAGS.contains(el.getTagName().toLowerCase())) {
                    String id = el.getAttribute("id");
                    if (id == null || id.isBlank()) continue;
                    MyBatisStatementFact stmt = new MyBatisStatementFact();
                    stmt.id = id.trim();
                    stmt.kind = el.getTagName().toLowerCase();
                    stmt.sqlText = flattenText(el).replaceAll("\\s+", " ").trim();
                    SqlExtractor.SqlResult res = sqlExtractor.analyze(stmt.sqlText);
                    stmt.tables.addAll(res.tables());
                    mapper.statements.add(stmt);
                }
            }
            return mapper;
        } catch (Exception e) {
            return null;
        }
    }

    private String flattenText(Node node) {
        StringBuilder sb = new StringBuilder();
        NodeList children = node.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child.getNodeType() == Node.TEXT_NODE || child.getNodeType() == Node.CDATA_SECTION_NODE) {
                sb.append(" ").append(child.getNodeValue());
            } else if (child instanceof Element el) {
                if ("where".equalsIgnoreCase(el.getTagName())) {
                    sb.append(" WHERE ").append(flattenText(el));
                } else if ("set".equalsIgnoreCase(el.getTagName())) {
                    sb.append(" SET ").append(flattenText(el));
                } else {
                    sb.append(" ").append(flattenText(el));
                }
            }
        }
        return sb.toString();
    }
}
