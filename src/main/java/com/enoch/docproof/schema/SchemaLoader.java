package com.enoch.docproof.schema;

import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 读 {@code src/main/resources/schema/*.yaml}。
 * <p>用 snakeyaml（Spring Boot 自带）而不是 Jackson，避免多引一个 dataformat 依赖。
 */
public final class SchemaLoader {

    private SchemaLoader() {
    }

    public static DocSchema loadResource(String fileName) {
        String path = "schema/" + fileName;
        try (InputStream in = SchemaLoader.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("classpath 下找不到 " + path);
            }
            return load(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static DocSchema load(InputStream in) {
        Map<String, Object> root = asMap(new Yaml().load(in));

        List<DocSchema.DetectGroup> groups = new ArrayList<>();
        List<String> mustHave = new ArrayList<>();
        List<String> mustNotHave = new ArrayList<>();
        Map<String, Object> detect = asMap(root.get("detect"));
        if (detect != null) {
            for (Object o : asList(detect.get("groups"))) {
                Map<String, Object> m = asMap(o);
                groups.add(new DocSchema.DetectGroup(
                        asInt(m.get("weight"), 1),
                        asStrList(m.get("words"))));
            }
            mustHave.addAll(asStrList(detect.get("mustHave")));
            mustNotHave.addAll(asStrList(detect.get("mustNotHave")));
        }

        List<DocSchema.FieldDef> fields = new ArrayList<>();
        for (Object o : asList(root.get("fields"))) {
            Map<String, Object> m = asMap(o);
            fields.add(new DocSchema.FieldDef(
                    str(m.get("name")),
                    str(m.get("semantics")),
                    str(m.get("type")),
                    str(m.get("pattern")),
                    asStrList(m.get("keywords")),
                    str(m.get("expand")),
                    asStrList(m.get("excludeIf")),
                    asStrList(m.get("requireIf"))));
        }

        List<DocSchema.ChecklistItem> checklist = new ArrayList<>();
        for (Object o : asList(root.get("missingCheck"))) {
            Map<String, Object> m = asMap(o);
            checklist.add(new DocSchema.ChecklistItem(
                    str(m.get("item")),
                    str(m.get("label")),
                    str(m.get("field")),
                    asStrList(m.get("keywords"))));
        }

        return new DocSchema(
                str(root.get("docType")),
                asInt(root.get("version"), 1),
                groups, mustHave, mustNotHave, fields, checklist);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : null;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object o) {
        return o instanceof List ? (List<Object>) o : List.of();
    }

    private static List<String> asStrList(Object o) {
        List<String> out = new ArrayList<>();
        for (Object x : asList(o)) {
            if (x != null) {
                out.add(x.toString());
            }
        }
        return out;
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }

    private static int asInt(Object o, int dft) {
        return o instanceof Number n ? n.intValue() : dft;
    }
}
