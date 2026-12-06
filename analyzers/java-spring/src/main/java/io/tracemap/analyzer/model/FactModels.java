package io.tracemap.analyzer.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Deterministic Phase A per-file fact records emitted by language analyzers.
 */
public final class FactModels {
    private FactModels() {}

    public static class FileFacts {
        public String file;
        public String sha256;
        public String lang;
        public String parseStatus = "ok";
        public List<TypeFact> types = new ArrayList<>();
        public List<ConstantFact> constants = new ArrayList<>();
        public List<SqlFact> sqlStrings = new ArrayList<>();
        public List<MyBatisMapperFact> mybatisMappers = new ArrayList<>();
        public Map<String, String> configProperties = new LinkedHashMap<>();
        public List<String> unresolvedTypes = new ArrayList<>();
    }

    public static class TypeFact {
        public String fqn;
        public String kind; // class | interface | enum | annotation | record
        public int line;
        public List<AnnotationFact> annotations = new ArrayList<>();
        public String extendsType;
        public List<String> implementsTypes = new ArrayList<>();
        public Map<String, List<String>> superTypeArgs = new LinkedHashMap<>();
        public List<FieldFact> fields = new ArrayList<>();
        public List<MethodFact> methods = new ArrayList<>();
    }

    public static class AnnotationFact {
        public String fqn;
        public String simpleName;
        public Map<String, Object> args = new LinkedHashMap<>();
    }

    public static class FieldFact {
        public String name;
        public String type;
        public String injected; // constructor | field | setter | null
        public String qualifier;
        public String valueExpr;
        public int line;
        public List<AnnotationFact> annotations = new ArrayList<>();
    }

    public static class MethodFact {
        public String sig;
        public String name;
        public String returnType;
        public int line;
        public List<AnnotationFact> annotations = new ArrayList<>();
        public List<ParamFact> params = new ArrayList<>();
        public List<CallFact> calls = new ArrayList<>();
        public Map<String, String> localVarTypes = new LinkedHashMap<>();
        public List<Integer> reflectionLines = new ArrayList<>();
    }

    public static class ParamFact {
        public String name;
        public String type;
        public List<AnnotationFact> annotations = new ArrayList<>();
    }

    public static class CallFact {
        public int line;
        public String receiverExpr;
        public String receiverType;
        public String method;
        public List<ArgExpr> argExprs = new ArrayList<>();
        public String chainedBaseUrl;
        public String chainedHttpMethod;
        public ArgExpr chainedUriExpr;
    }

    public static class ArgExpr {
        public String kind; // literal | const | name | param | concat | format | env | unknown
        public String value;
        public Integer paramIndex;
        public List<ArgExpr> parts = new ArrayList<>();

        public ArgExpr() {}

        public ArgExpr(String kind, String value) {
            this.kind = kind;
            this.value = value;
        }
    }

    public static class ConstantFact {
        public String fqn;
        public String value;
        public int line;
    }

    public static class SqlFact {
        public int line;
        public String text;
        public String inMethod;
        public List<String> tables = new ArrayList<>();
        public String intent; // read | write | unknown
    }

    public static class MyBatisMapperFact {
        public String namespace;
        public List<MyBatisStatementFact> statements = new ArrayList<>();
    }

    public static class MyBatisStatementFact {
        public String id;
        public String kind; // select | insert | update | delete
        public int line;
        public String sqlText;
        public List<String> tables = new ArrayList<>();
    }
}
