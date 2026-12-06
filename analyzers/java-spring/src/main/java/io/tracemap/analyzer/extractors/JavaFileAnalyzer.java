package io.tracemap.analyzer.extractors;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Modifier;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.resolution.TypeSolver;
import com.github.javaparser.resolution.types.ResolvedType;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.CombinedTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.JavaParserTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;
import io.tracemap.analyzer.model.FactModels.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Phase A per-file Java analyzer using JavaParser + JavaSymbolSolver.
 */
public class JavaFileAnalyzer {
    private final ThreadLocal<JavaParser> parserLocal;

    public JavaFileAnalyzer(List<Path> sourceRoots) {
        CombinedTypeSolver solver = new CombinedTypeSolver();
        solver.add(new ReflectionTypeSolver(false));
        for (Path root : sourceRoots) {
            if (Files.isDirectory(root)) {
                try {
                    solver.add(new JavaParserTypeSolver(root));
                } catch (Exception ignored) {}
            }
        }
        this.parserLocal = ThreadLocal.withInitial(() -> {
            ParserConfiguration config = new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21)
                .setSymbolResolver(new JavaSymbolSolver(solver));
            return new JavaParser(config);
        });
    }

    public FileFacts analyze(Path file, String relPath, String sha256) {
        FileFacts facts = new FileFacts();
        facts.file = relPath;
        facts.sha256 = sha256;
        facts.lang = "java";

        try {
            String src = Files.readString(file, StandardCharsets.UTF_8);
            var parseResult = parserLocal.get().parse(src);
            if (!parseResult.isSuccessful() || parseResult.getResult().isEmpty()) {
                facts.parseStatus = "failed";
                return facts;
            }
            CompilationUnit cu = parseResult.getResult().get();
            String pkg = cu.getPackageDeclaration().map(p -> p.getNameAsString()).orElse("");
            Map<String, String> imports = collectImports(cu);

            for (TypeDeclaration<?> td : cu.getTypes()) {
                processType(td, pkg, imports, facts);
            }
        } catch (Exception e) {
            facts.parseStatus = "partial";
        }
        return facts;
    }

    private void processType(TypeDeclaration<?> td, String pkg, Map<String, String> imports, FileFacts facts) {
        TypeFact tf = new TypeFact();
        tf.fqn = td.getFullyQualifiedName().orElse(pkg.isEmpty() ? td.getNameAsString() : pkg + "." + td.getNameAsString());
        tf.line = td.getBegin().map(p -> p.line).orElse(1);
        tf.kind = switch (td) {
            case ClassOrInterfaceDeclaration cid -> cid.isInterface() ? "interface" : "class";
            case EnumDeclaration ed -> "enum";
            case AnnotationDeclaration ad -> "annotation";
            case RecordDeclaration rd -> "record";
            default -> "class";
        };

        for (AnnotationExpr ann : td.getAnnotations()) {
            tf.annotations.add(extractAnnotation(ann, imports, pkg));
        }
        boolean hasRequiredArgs = tf.annotations.stream()
            .anyMatch(a -> "RequiredArgsConstructor".equals(a.simpleName) || "AllArgsConstructor".equals(a.simpleName));

        if (td instanceof ClassOrInterfaceDeclaration cid) {
            cid.getExtendedTypes().stream().findFirst().ifPresent(ext -> {
                tf.extendsType = resolveTypeName(ext, imports, pkg, facts);
                extractTypeArgs(ext, tf.extendsType, imports, pkg, facts, tf);
            });
            for (ClassOrInterfaceType impl : cid.getImplementedTypes()) {
                String implFqn = resolveTypeName(impl, imports, pkg, facts);
                tf.implementsTypes.add(implFqn);
                extractTypeArgs(impl, implFqn, imports, pkg, facts, tf);
            }
        }

        // Constructor parameter names for constructor injection detection
        Set<String> ctorParamTypes = new HashSet<>();
        for (ConstructorDeclaration cd : td.getConstructors()) {
            for (Parameter p : cd.getParameters()) {
                ctorParamTypes.add(resolveTypeName(p.getType(), imports, pkg, facts));
            }
        }

        Map<String, String> fieldTypes = new LinkedHashMap<>();
        for (FieldDeclaration fd : td.getFields()) {
            String fType = resolveTypeName(fd.getCommonType(), imports, pkg, facts);
            List<AnnotationFact> fAnns = new ArrayList<>();
            for (AnnotationExpr ann : fd.getAnnotations()) {
                fAnns.add(extractAnnotation(ann, imports, pkg));
            }
            boolean isStatic = fd.hasModifier(Modifier.Keyword.STATIC);
            boolean isFinal = fd.hasModifier(Modifier.Keyword.FINAL);

            for (VariableDeclarator vd : fd.getVariables()) {
                String fName = vd.getNameAsString();
                fieldTypes.put(fName, fType);

                if (isStatic && isFinal && vd.getInitializer().isPresent()) {
                    ArgExpr initExpr = toArgExpr(vd.getInitializer().get(), Map.of(), imports, pkg, tf.fqn);
                    if ("literal".equals(initExpr.kind) || "concat".equals(initExpr.kind)) {
                        ConstantFact cf = new ConstantFact();
                        cf.fqn = tf.fqn + "#" + fName;
                        cf.value = flattenLiteral(initExpr);
                        cf.line = vd.getBegin().map(p -> p.line).orElse(1);
                        if (cf.value != null) facts.constants.add(cf);
                    }
                }

                FieldFact ff = new FieldFact();
                ff.name = fName;
                ff.type = fType;
                ff.line = vd.getBegin().map(p -> p.line).orElse(1);
                ff.annotations = fAnns;

                for (AnnotationFact af : fAnns) {
                    if ("Autowired".equals(af.simpleName) || "Inject".equals(af.simpleName) || "Resource".equals(af.simpleName)) {
                        ff.injected = "field";
                    } else if ("Qualifier".equals(af.simpleName)) {
                        ff.qualifier = stringVal(af.args.get("value"));
                    } else if ("Value".equals(af.simpleName)) {
                        ff.valueExpr = stringVal(af.args.get("value"));
                    }
                }
                if (ff.injected == null && !isStatic) {
                    if (isFinal && !vd.getInitializer().isPresent() && (hasRequiredArgs || !td.getConstructors().isEmpty())) {
                        ff.injected = "constructor";
                    } else if (ctorParamTypes.contains(fType)) {
                        ff.injected = "constructor";
                    }
                }
                tf.fields.add(ff);
            }
        }

        // Handle record components as constructor-injected fields if spring bean
        if (td instanceof RecordDeclaration rd) {
            for (Parameter p : rd.getParameters()) {
                String pType = resolveTypeName(p.getType(), imports, pkg, facts);
                FieldFact ff = new FieldFact();
                ff.name = p.getNameAsString();
                ff.type = pType;
                ff.injected = "constructor";
                ff.line = p.getBegin().map(pos -> pos.line).orElse(tf.line);
                fieldTypes.put(ff.name, pType);
                tf.fields.add(ff);
            }
        }

        for (MethodDeclaration md : td.getMethods()) {
            MethodFact mf = processMethod(md, tf.fqn, pkg, imports, fieldTypes, facts);
            tf.methods.add(mf);
        }

        facts.types.add(tf);

        // Nested types
        for (BodyDeclaration<?> member : td.getMembers()) {
            if (member instanceof TypeDeclaration<?> nested) {
                processType(nested, pkg, imports, facts);
            }
        }
    }

    private MethodFact processMethod(MethodDeclaration md, String ownerFqn, String pkg,
                                     Map<String, String> imports, Map<String, String> fieldTypes,
                                     FileFacts facts) {
        MethodFact mf = new MethodFact();
        mf.name = md.getNameAsString();
        mf.line = md.getBegin().map(p -> p.line).orElse(1);
        mf.returnType = resolveTypeName(md.getType(), imports, pkg, facts);

        Map<String, Integer> paramIndexMap = new LinkedHashMap<>();
        Map<String, String> varTypes = new LinkedHashMap<>(fieldTypes);

        List<String> paramTypeNames = new ArrayList<>();
        List<Parameter> params = md.getParameters();
        for (int i = 0; i < params.size(); i++) {
            Parameter p = params.get(i);
            String pType = resolveTypeName(p.getType(), imports, pkg, facts);
            paramTypeNames.add(simpleName(pType));
            paramIndexMap.put(p.getNameAsString(), i);
            varTypes.put(p.getNameAsString(), pType);

            ParamFact pf = new ParamFact();
            pf.name = p.getNameAsString();
            pf.type = pType;
            for (AnnotationExpr ann : p.getAnnotations()) {
                pf.annotations.add(extractAnnotation(ann, imports, pkg));
            }
            mf.params.add(pf);
        }
        mf.sig = mf.name + "(" + String.join(",", paramTypeNames) + ")";

        for (AnnotationExpr ann : md.getAnnotations()) {
            mf.annotations.add(extractAnnotation(ann, imports, pkg));
        }

        // Local variables
        md.findAll(VariableDeclarator.class).forEach(vd -> {
            String vType = resolveTypeName(vd.getType(), imports, pkg, facts);
            if (!"var".equals(vType)) {
                varTypes.put(vd.getNameAsString(), vType);
                mf.localVarTypes.put(vd.getNameAsString(), vType);
            } else if (vd.getInitializer().isPresent()) {
                String inferred = inferExprType(vd.getInitializer().get(), varTypes, imports, pkg);
                if (inferred != null) {
                    varTypes.put(vd.getNameAsString(), inferred);
                    mf.localVarTypes.put(vd.getNameAsString(), inferred);
                }
            }
        });

        // Method calls
        md.findAll(MethodCallExpr.class).forEach(mce -> {
            int line = mce.getBegin().map(p -> p.line).orElse(mf.line);
            String mName = mce.getNameAsString();

            // Check reflection / dynamic patterns
            if (("forName".equals(mName) && mce.getScope().map(s -> s.toString().endsWith("Class")).orElse(false))
                || "invoke".equals(mName) && mce.getScope().map(s -> s.toString().contains("Method")).orElse(false)
                || "getBean".equals(mName)) {
                mf.reflectionLines.add(line);
            }

            CallFact cf = new CallFact();
            cf.line = line;
            cf.method = mName;
            cf.receiverExpr = mce.getScope().map(Expression::toString).orElse("this");
            cf.receiverType = resolveReceiverType(mce, ownerFqn, varTypes, imports, pkg);

            for (Expression arg : mce.getArguments()) {
                cf.argExprs.add(toArgExpr(arg, paramIndexMap, imports, pkg, ownerFqn));
            }

            // Detect WebClient fluent chain: webClient.get().uri(...).retrieve()...
            detectWebClientChain(mce, cf, paramIndexMap, imports, pkg, ownerFqn);

            mf.calls.add(cf);
        });

        // Method references (e.g., this::helper)
        md.findAll(MethodReferenceExpr.class).forEach(mre -> {
            CallFact cf = new CallFact();
            cf.line = mre.getBegin().map(p -> p.line).orElse(mf.line);
            cf.method = mre.getIdentifier();
            cf.receiverExpr = mre.getScope().toString();
            cf.receiverType = inferExprType(mre.getScope(), varTypes, imports, pkg);
            if (cf.receiverType == null && "this".equals(cf.receiverExpr)) {
                cf.receiverType = ownerFqn;
            }
            mf.calls.add(cf);
        });

        return mf;
    }

    private void detectWebClientChain(MethodCallExpr mce, CallFact cf, Map<String, Integer> paramIndexMap,
                                      Map<String, String> imports, String pkg, String ownerFqn) {
        if (!"uri".equals(cf.method) || mce.getArguments().isEmpty()) return;
        // Walk scope chain for .get()/.post()/.put()/.delete()/.patch() and baseUrl(...)
        Expression scope = mce.getScope().orElse(null);
        while (scope instanceof MethodCallExpr prev) {
            String pm = prev.getNameAsString().toUpperCase(Locale.ROOT);
            if (Set.of("GET", "POST", "PUT", "DELETE", "PATCH").contains(pm)) {
                cf.chainedHttpMethod = pm;
                cf.chainedUriExpr = toArgExpr(mce.getArgument(0), paramIndexMap, imports, pkg, ownerFqn);
            } else if ("BASEURL".equals(pm) && !prev.getArguments().isEmpty()) {
                cf.chainedBaseUrl = flattenLiteral(toArgExpr(prev.getArgument(0), paramIndexMap, imports, pkg, ownerFqn));
            }
            scope = prev.getScope().orElse(null);
        }
    }

    private String resolveReceiverType(MethodCallExpr mce, String ownerFqn, Map<String, String> varTypes,
                                       Map<String, String> imports, String pkg) {
        if (mce.getScope().isEmpty()) {
            return ownerFqn;
        }
        Expression scope = mce.getScope().get();
        if (scope.isThisExpr()) return ownerFqn;

        // Try JavaSymbolSolver first
        try {
            ResolvedType rt = scope.calculateResolvedType();
            if (rt.isReferenceType()) {
                return rt.asReferenceType().getQualifiedName();
            }
        } catch (Exception ignored) {}

        // Fallback to local/field/import map
        String inferred = inferExprType(scope, varTypes, imports, pkg);
        return inferred != null ? inferred : scope.toString();
    }

    private String inferExprType(Expression expr, Map<String, String> varTypes,
                                 Map<String, String> imports, String pkg) {
        if (expr instanceof NameExpr ne) {
            String name = ne.getNameAsString();
            if (varTypes.containsKey(name)) return varTypes.get(name);
            if (imports.containsKey(name)) return imports.get(name);
            return Character.isUpperCase(name.charAt(0)) ? (pkg.isEmpty() ? name : pkg + "." + name) : null;
        }
        if (expr instanceof FieldAccessExpr fa && fa.getScope().isThisExpr()) {
            return varTypes.get(fa.getNameAsString());
        }
        if (expr instanceof ObjectCreationExpr oce) {
            return resolveClassTypeName(oce.getType().getNameWithScope(), imports, pkg);
        }
        if (expr instanceof MethodCallExpr mce) {
            try {
                ResolvedType rt = mce.calculateResolvedType();
                if (rt.isReferenceType()) return rt.asReferenceType().getQualifiedName();
            } catch (Exception ignored) {}
            if (mce.getScope().isPresent()) {
                String scopeType = inferExprType(mce.getScope().get(), varTypes, imports, pkg);
                if (scopeType != null && scopeType.contains("WebClient")) {
                    return "org.springframework.web.reactive.function.client.WebClient";
                }
            }
        }
        return null;
    }

    private ArgExpr toArgExpr(Expression expr, Map<String, Integer> paramIndexMap,
                              Map<String, String> imports, String pkg, String ownerFqn) {
        if (expr instanceof StringLiteralExpr sle) {
            return new ArgExpr("literal", sle.asString());
        }
        if (expr instanceof TextBlockLiteralExpr tbe) {
            return new ArgExpr("literal", tbe.asString());
        }
        if (expr instanceof NameExpr ne) {
            String name = ne.getNameAsString();
            if (paramIndexMap.containsKey(name)) {
                ArgExpr ae = new ArgExpr("param", name);
                ae.paramIndex = paramIndexMap.get(name);
                return ae;
            }
            // Could be a constant in the same class or local var
            ArgExpr ae = new ArgExpr("name", name);
            return ae;
        }
        if (expr instanceof FieldAccessExpr fa) {
            String scope = fa.getScope().toString();
            String fqn = imports.getOrDefault(scope, pkg.isEmpty() ? scope : pkg + "." + scope);
            if ("this".equals(scope)) fqn = ownerFqn;
            return new ArgExpr("const", fqn + "#" + fa.getNameAsString());
        }
        if (expr instanceof BinaryExpr be && be.getOperator() == BinaryExpr.Operator.PLUS) {
            ArgExpr ae = new ArgExpr("concat", null);
            ae.parts.add(toArgExpr(be.getLeft(), paramIndexMap, imports, pkg, ownerFqn));
            ae.parts.add(toArgExpr(be.getRight(), paramIndexMap, imports, pkg, ownerFqn));
            return ae;
        }
        if (expr instanceof MethodCallExpr mce) {
            String m = mce.getNameAsString();
            if ("format".equals(m) && !mce.getArguments().isEmpty()) {
                ArgExpr ae = new ArgExpr("format", null);
                for (Expression a : mce.getArguments()) {
                    ae.parts.add(toArgExpr(a, paramIndexMap, imports, pkg, ownerFqn));
                }
                return ae;
            }
            if ("getProperty".equals(m) && !mce.getArguments().isEmpty()) {
                ArgExpr inner = toArgExpr(mce.getArgument(0), paramIndexMap, imports, pkg, ownerFqn);
                return new ArgExpr("env", inner.value);
            }
        }
        return new ArgExpr("unknown", expr.toString());
    }

    private String flattenLiteral(ArgExpr ae) {
        if (ae == null) return null;
        if ("literal".equals(ae.kind)) return ae.value;
        if ("concat".equals(ae.kind)) {
            StringBuilder sb = new StringBuilder();
            for (ArgExpr p : ae.parts) {
                String s = flattenLiteral(p);
                if (s == null) return null;
                sb.append(s);
            }
            return sb.toString();
        }
        return null;
    }

    private AnnotationFact extractAnnotation(AnnotationExpr ann, Map<String, String> imports, String pkg) {
        AnnotationFact af = new AnnotationFact();
        af.simpleName = ann.getName().getIdentifier();
        af.fqn = resolveClassTypeName(ann.getNameAsString(), imports, pkg);
        if (ann instanceof SingleMemberAnnotationExpr sm) {
            af.args.put("value", extractAnnotationValue(sm.getMemberValue()));
        } else if (ann instanceof NormalAnnotationExpr nm) {
            for (MemberValuePair pair : nm.getPairs()) {
                af.args.put(pair.getNameAsString(), extractAnnotationValue(pair.getValue()));
            }
        }
        return af;
    }

    private Object extractAnnotationValue(Expression expr) {
        if (expr instanceof StringLiteralExpr sle) return sle.asString();
        if (expr instanceof TextBlockLiteralExpr tbe) return tbe.asString();
        if (expr instanceof BooleanLiteralExpr ble) return ble.getValue();
        if (expr instanceof ArrayInitializerExpr aie) {
            List<Object> vals = new ArrayList<>();
            for (Expression v : aie.getValues()) vals.add(extractAnnotationValue(v));
            return vals;
        }
        if (expr instanceof FieldAccessExpr fa) return fa.toString();
        return expr.toString();
    }

    private void extractTypeArgs(ClassOrInterfaceType cit, String resolvedBase, Map<String, String> imports,
                                 String pkg, FileFacts facts, TypeFact tf) {
        cit.getTypeArguments().ifPresent(args -> {
            List<String> list = new ArrayList<>();
            for (Type t : args) {
                list.add(resolveTypeName(t, imports, pkg, facts));
            }
            tf.superTypeArgs.put(resolvedBase, list);
        });
    }

    private String resolveTypeName(Type type, Map<String, String> imports, String pkg, FileFacts facts) {
        if (type.isVarType()) return "var";
        if (type.isVoidType()) return "void";
        if (type.isPrimitiveType()) return type.asString();
        if (type.isArrayType()) return resolveTypeName(type.asArrayType().getComponentType(), imports, pkg, facts) + "[]";
        if (type.isClassOrInterfaceType()) {
            ClassOrInterfaceType cit = type.asClassOrInterfaceType();
            try {
                ResolvedType rt = cit.resolve();
                if (rt.isReferenceType()) return rt.asReferenceType().getQualifiedName();
            } catch (Exception ignored) {}
            String fqn = resolveClassTypeName(cit.getName().getIdentifier(), imports, pkg);
            if (!fqn.contains(".") && !facts.unresolvedTypes.contains(fqn)) {
                facts.unresolvedTypes.add(fqn);
            }
            return fqn;
        }
        return type.asString();
    }

    private String resolveClassTypeName(String name, Map<String, String> imports, String pkg) {
        if (name.contains(".")) return name;
        if (imports.containsKey(name)) return imports.get(name);
        if (JAVA_LANG.contains(name)) return "java.lang." + name;
        return pkg.isEmpty() ? name : pkg + "." + name;
    }

    private Map<String, String> collectImports(CompilationUnit cu) {
        Map<String, String> map = new HashMap<>();
        cu.getImports().forEach(imp -> {
            if (!imp.isAsterisk() && !imp.isStatic()) {
                String fqn = imp.getNameAsString();
                int idx = fqn.lastIndexOf('.');
                if (idx >= 0) map.put(fqn.substring(idx + 1), fqn);
            }
        });
        return map;
    }

    private static String simpleName(String fqn) {
        if (fqn == null) return "";
        int idx = fqn.lastIndexOf('.');
        return idx >= 0 ? fqn.substring(idx + 1) : fqn;
    }

    private static String stringVal(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static final Set<String> JAVA_LANG = Set.of(
        "String", "Object", "Integer", "Long", "Double", "Float", "Boolean",
        "Byte", "Short", "Character", "Void", "Number", "Class", "Exception", "RuntimeException"
    );
}
