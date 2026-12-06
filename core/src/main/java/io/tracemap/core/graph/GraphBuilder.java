package io.tracemap.core.graph;

import io.tracemap.analyzer.model.FactModels.*;
import io.tracemap.analyzer.sql.SqlExtractor;
import io.tracemap.core.rules.RuleSet;
import io.tracemap.core.rules.RulesEngine;
import io.tracemap.core.store.TracemapStore;

import java.sql.SQLException;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Phase B: Global resolution and graph construction (Stages 3-8 & 10).
 */
public class GraphBuilder {
    private static final Set<String> SPRING_HTTP_METHODS = Set.of(
        "RequestMapping", "GetMapping", "PostMapping", "PutMapping", "DeleteMapping", "PatchMapping"
    );
    private static final Set<String> BEAN_ANNOTATIONS = Set.of(
        "Service", "Component", "Repository", "Controller", "RestController", "Configuration"
    );

    public record FileWithId(long fileId, FileFacts facts) {}

    private record InferredWrapper(String kind, int paramIndex, String httpMethod, String intent) {}
    // kind: "http" | "sql" | "messaging"

    public Map<String, Object> buildAndPersist(TracemapStore store, long repoId, String serviceName,
                                               List<FileWithId> files, RuleSet rules) throws SQLException {
        // Collect global maps
        Map<String, TypeFact> typesByFqn = new LinkedHashMap<>();
        Map<String, Long> typeFileId = new HashMap<>();
        Map<String, String> constants = new LinkedHashMap<>();
        Map<String, String> configProps = new LinkedHashMap<>();
        Map<String, MyBatisMapperFact> mybatisMappers = new LinkedHashMap<>();

        for (FileWithId fw : files) {
            FileFacts f = fw.facts();
            for (ConstantFact c : f.constants) constants.put(c.fqn, c.value);
            configProps.putAll(f.configProperties);
            for (MyBatisMapperFact m : f.mybatisMappers) mybatisMappers.put(m.namespace, m);
            for (TypeFact tf : f.types) {
                typesByFqn.put(tf.fqn, tf);
                typeFileId.put(tf.fqn, fw.fileId());
            }
        }

        ValueResolver resolver = new ValueResolver(constants, configProps);
        SqlExtractor sqlExtractor = new SqlExtractor();

        // Stage 3: Inheritance, interfaces, bean wiring, entities
        Map<String, List<TypeFact>> implsByInterface = new HashMap<>();
        Map<String, List<TypeFact>> beansByType = new HashMap<>();
        Map<String, String> entityTableByFqn = new HashMap<>();
        Map<String, String> jpaRepoEntity = new HashMap<>();
        Map<String, AnnotationFact> feignClients = new HashMap<>();

        for (TypeFact tf : typesByFqn.values()) {
            for (String impl : tf.implementsTypes) {
                implsByInterface.computeIfAbsent(impl, k -> new ArrayList<>()).add(tf);
            }
            if (tf.extendsType != null) {
                implsByInterface.computeIfAbsent(tf.extendsType, k -> new ArrayList<>()).add(tf);
            }
            if (isBean(tf)) {
                beansByType.computeIfAbsent(tf.fqn, k -> new ArrayList<>()).add(tf);
                for (String impl : tf.implementsTypes) {
                    beansByType.computeIfAbsent(impl, k -> new ArrayList<>()).add(tf);
                }
                if (tf.extendsType != null) {
                    beansByType.computeIfAbsent(tf.extendsType, k -> new ArrayList<>()).add(tf);
                }
            }
            // Entity -> Table
            if (hasAnnotation(tf, "Entity") || hasAnnotation(tf, "Table")) {
                String tableName = extractTableName(tf);
                entityTableByFqn.put(tf.fqn, tableName);
            }
            // Spring Data JpaRepository<Entity, ID>
            for (var entry : tf.superTypeArgs.entrySet()) {
                if (entry.getKey().endsWith("Repository") && !entry.getValue().isEmpty()) {
                    jpaRepoEntity.put(tf.fqn, entry.getValue().get(0));
                }
            }
            // @FeignClient
            AnnotationFact fc = findAnnotation(tf, "FeignClient");
            if (fc != null) {
                feignClients.put(tf.fqn, fc);
            }
        }

        // Field @Value resolution per type
        Map<String, Map<String, String>> fieldValuesByType = new HashMap<>();
        for (TypeFact tf : typesByFqn.values()) {
            Map<String, String> fv = new HashMap<>();
            for (FieldFact ff : tf.fields) {
                if (ff.valueExpr != null) {
                    var rv = resolver.resolveStringTemplate(ff.valueExpr);
                    if (rv.value() != null) fv.put(ff.name, rv.value());
                }
            }
            fieldValuesByType.put(tf.fqn, fv);
        }

        // Stage 7: Wrapper inference (fixed-point)
        Map<String, InferredWrapper> inferredWrappers = inferWrappers(typesByFqn, rules);

        // Prepare graph stats
        final int[] stats = new int[5]; // endpoints, jobs, listeners, tables, unresolved

        store.writeInTransaction(writer -> {
            writer.clearRepoGraph(repoId);

            // Create METHOD nodes for all methods in non-ignored classes
            Map<String, Long> methodNodeIds = new HashMap<>();
            for (TypeFact tf : typesByFqn.values()) {
                if (RulesEngine.isTypeIgnored(rules, tf.fqn)) continue;
                Long fid = typeFileId.get(tf.fqn);
                for (MethodFact mf : tf.methods) {
                    String mKey = tf.fqn + "#" + mf.sig;
                    String mName = simpleName(tf.fqn) + "." + mf.name;
                    long mid = writer.upsertNode(repoId, "METHOD", mKey, mName,
                        Map.of("fqn", tf.fqn, "sig", mf.sig), fid, mf.line);
                    methodNodeIds.put(mKey, mid);
                }
            }

            // Stage 4: Entry-point extraction
            for (TypeFact tf : typesByFqn.values()) {
                if (RulesEngine.isTypeIgnored(rules, tf.fqn)) continue;
                Long fid = typeFileId.get(tf.fqn);

                ControllerMeta ctrl = resolveControllerMeta(tf, typesByFqn, rules, resolver);
                for (MethodFact mf : tf.methods) {
                    String mKey = tf.fqn + "#" + mf.sig;
                    Long handlerId = methodNodeIds.get(mKey);
                    if (handlerId == null) continue;

                    // HTTP Endpoints
                    if (ctrl.isController) {
                        List<EndpointMapping> mappings = extractMethodMappings(mf, tf, typesByFqn, resolver, rules);
                        for (EndpointMapping em : mappings) {
                            String fullPath = joinPaths(ctrl.basePath, em.path());
                            if (RulesEngine.isEndpointIgnored(rules, fullPath)) continue;
                            for (String httpMethod : em.httpMethods()) {
                                String epKey = serviceName + ":" + httpMethod + ":" + fullPath;
                                String epName = httpMethod + " " + fullPath;
                                long epId = writer.upsertNode(repoId, "ENDPOINT", epKey, epName,
                                    Map.of("httpMethod", httpMethod, "path", fullPath, "serviceName", serviceName,
                                        "handler", mKey),
                                    fid, mf.line);
                                long eId = writer.upsertEdge(epId, handlerId, "TRIGGERS", "certain", "static", Map.of());
                                if (fid != null) writer.addEvidence(eId, fid, mf.line, epName);
                                stats[0]++;
                            }
                        }
                    }

                    // @Scheduled Jobs
                    AnnotationFact sched = findAnnotation(mf, "Scheduled");
                    if (sched != null) {
                        String jobKey = serviceName + ":job:" + simpleName(tf.fqn) + "." + mf.name;
                        String jobName = simpleName(tf.fqn) + "." + mf.name;
                        long jobId = writer.upsertNode(repoId, "JOB", jobKey, jobName,
                            Map.of("schedule", sched.args, "handler", mKey), fid, mf.line);
                        long eId = writer.upsertEdge(jobId, handlerId, "TRIGGERS", "certain", "static", Map.of());
                        if (fid != null) writer.addEvidence(eId, fid, mf.line, "@Scheduled " + jobName);
                        stats[1]++;
                    }

                    // @KafkaListener / @RabbitListener
                    AnnotationFact kafkaAnn = findAnnotation(mf, "KafkaListener");
                    if (kafkaAnn != null) {
                        List<String> topics = extractTopics(kafkaAnn, resolver);
                        for (String topic : topics) {
                            String lKey = serviceName + ":kafka:" + topic + ":" + mf.name;
                            long lId = writer.upsertNode(repoId, "LISTENER", lKey, "Kafka: " + topic,
                                Map.of("topic", topic, "handler", mKey), fid, mf.line);
                            long tId = writer.upsertNode(null, "TOPIC", "kafka:" + topic, topic,
                                Map.of("broker", "kafka"), null, null);
                            long e1 = writer.upsertEdge(tId, lId, "CONSUMES", "certain", "static", Map.of());
                            long e2 = writer.upsertEdge(lId, handlerId, "TRIGGERS", "certain", "static", Map.of());
                            if (fid != null) {
                                writer.addEvidence(e1, fid, mf.line, "@KafkaListener(" + topic + ")");
                                writer.addEvidence(e2, fid, mf.line, simpleName(tf.fqn) + "." + mf.name);
                            }
                            stats[2]++;
                        }
                    }
                    AnnotationFact rabbitAnn = findAnnotation(mf, "RabbitListener");
                    if (rabbitAnn != null) {
                        List<String> queues = extractTopics(rabbitAnn, resolver);
                        for (String q : queues) {
                            String lKey = serviceName + ":rabbit:" + q + ":" + mf.name;
                            long lId = writer.upsertNode(repoId, "LISTENER", lKey, "Rabbit: " + q,
                                Map.of("queue", q, "handler", mKey), fid, mf.line);
                            long tId = writer.upsertNode(null, "TOPIC", "rabbit:" + q, q,
                                Map.of("broker", "rabbitmq"), null, null);
                            long e1 = writer.upsertEdge(tId, lId, "CONSUMES", "certain", "static", Map.of());
                            long e2 = writer.upsertEdge(lId, handlerId, "TRIGGERS", "certain", "static", Map.of());
                            if (fid != null) writer.addEvidence(e1, fid, mf.line, "@RabbitListener(" + q + ")");
                            stats[2]++;
                        }
                    }

                    // @Cacheable
                    AnnotationFact cacheAnn = findAnnotation(mf, "Cacheable");
                    if (cacheAnn != null) {
                        List<String> caches = extractTopics(cacheAnn, resolver);
                        for (String c : caches) {
                            long cId = writer.upsertNode(null, "CACHE", "cache:" + c, c, Map.of(), null, null);
                            long ce = writer.upsertEdge(handlerId, cId, "READS", "certain", "static", Map.of("cache", true));
                            if (fid != null) writer.addEvidence(ce, fid, mf.line, "@Cacheable(" + c + ")");
                        }
                    }
                }
            }

            // Stage 5 & 8: Call graph + Sink detection
            for (TypeFact tf : typesByFqn.values()) {
                if (RulesEngine.isTypeIgnored(rules, tf.fqn)) continue;
                Long fid = typeFileId.get(tf.fqn);
                Map<String, String> fieldVals = fieldValuesByType.getOrDefault(tf.fqn, Map.of());

                for (MethodFact mf : tf.methods) {
                    String callerKey = tf.fqn + "#" + mf.sig;
                    Long callerId = methodNodeIds.get(callerKey);
                    if (callerId == null) continue;

                    // Reflection warnings
                    for (int rLine : mf.reflectionLines) {
                        String uKey = "unresolved:reflection:" + callerKey + ":" + rLine;
                        long uId = writer.upsertNode(repoId, "UNRESOLVED", uKey, "Reflection / dynamic call",
                            Map.of("category", "reflection"), fid, rLine);
                        long ue = writer.upsertEdge(callerId, uId, "CALLS", "unresolved", "static", Map.of());
                        if (fid != null) writer.addEvidence(ue, fid, rLine, "Dynamic reflection call");
                        writer.addUnresolved(repoId, callerId, fid, rLine, "reflection",
                            simpleName(tf.fqn) + "." + mf.name, Map.of("method", callerKey));
                        stats[4]++;
                    }

                    for (CallFact cf : mf.calls) {
                        if (RulesEngine.isTypeIgnored(rules, cf.receiverType)) continue;

                        // 1. Manual override check
                        String callSiteKey = tf.fqn + "#" + mf.name + ":" + cf.line;
                        RuleSet.OverrideRule override = findOverride(rules, callSiteKey);
                        if (override != null) {
                            emitHttpSink(writer, callerId, fid, cf.line, override.httpMethod, override.path,
                                override.service, "certain", "declared", "Override: " + callSiteKey);
                            continue;
                        }

                        // 2. WebClient fluent chain
                        if (cf.chainedHttpMethod != null && cf.chainedUriExpr != null) {
                            var rv = resolver.resolveArg(cf.chainedUriExpr, fieldVals);
                            String url = rv.value() != null ? rv.value() : "{?}";
                            if (cf.chainedBaseUrl != null && !url.startsWith("http")) {
                                url = cf.chainedBaseUrl + url;
                            }
                            if (rv.isUnresolved()) {
                                emitUnresolvedCall(writer, repoId, callerId, fid, cf, "dynamic_url",
                                    "WebClient.uri", stats);
                            } else {
                                String conf = rv.isPartial() ? "partial" : "high";
                                emitHttpSink(writer, callerId, fid, cf.line, cf.chainedHttpMethod, url,
                                    null, conf, "static", "WebClient " + cf.chainedHttpMethod + " " + url);
                            }
                            continue;
                        }

                        // 3. Rule-based HTTP client
                        RuleSet.HttpClientRule httpRule = matchHttpRule(rules, cf);
                        if (httpRule != null) {
                            String httpMethod = resolveHttpMethod(httpRule, cf);
                            ArgExpr urlArg = cf.argExprs.size() > httpRule.urlArg ? cf.argExprs.get(httpRule.urlArg) : null;
                            var rv = resolver.resolveArg(urlArg, fieldVals);
                            if (rv.isUnresolved() || rv.value() == null) {
                                emitUnresolvedCall(writer, repoId, callerId, fid, cf, "dynamic_url",
                                    simpleName(cf.receiverType) + "." + cf.method, stats);
                            } else {
                                String svcHint = null;
                                if (httpRule.serviceHintArg != null && cf.argExprs.size() > httpRule.serviceHintArg) {
                                    svcHint = resolver.resolveArg(cf.argExprs.get(httpRule.serviceHintArg), fieldVals).value();
                                }
                                String conf = rv.isPartial() ? "partial" : "high";
                                String src = httpRule.id != null && httpRule.id.startsWith("spring-") ? "static" : "rule";
                                emitHttpSink(writer, callerId, fid, cf.line, httpMethod, rv.value(), svcHint,
                                    conf, src, cf.receiverExpr + "." + cf.method);
                            }
                            continue;
                        }

                        // 4. Rule-based Messaging
                        RuleSet.MessagingRule msgRule = matchMessagingRule(rules, cf);
                        if (msgRule != null) {
                            ArgExpr topicArg = cf.argExprs.size() > msgRule.topicArg ? cf.argExprs.get(msgRule.topicArg) : null;
                            var rv = resolver.resolveArg(topicArg, fieldVals);
                            if (rv.isUnresolved() || rv.value() == null) {
                                emitUnresolvedCall(writer, repoId, callerId, fid, cf, "unknown_topic",
                                    simpleName(cf.receiverType) + "." + cf.method, stats);
                            } else {
                                String broker = cf.receiverType != null && cf.receiverType.contains("Rabbit") ? "rabbit" : "kafka";
                                long tId = writer.upsertNode(null, "TOPIC", broker + ":" + rv.value(), rv.value(),
                                    Map.of("broker", broker), null, null);
                                String edgeKind = "consume".equalsIgnoreCase(msgRule.role) ? "CONSUMES" : "PUBLISHES";
                                String conf = rv.isPartial() ? "partial" : "certain";
                                long eId = writer.upsertEdge(callerId, tId, edgeKind, conf, "static", Map.of());
                                if (fid != null) writer.addEvidence(eId, fid, cf.line, cf.receiverExpr + "." + cf.method);
                            }
                            continue;
                        }

                        // 5. Rule-based SQL / JdbcTemplate
                        RuleSet.SqlRule sqlRule = matchSqlRule(rules, cf);
                        if (sqlRule != null) {
                            ArgExpr sqlArg = cf.argExprs.size() > sqlRule.sqlArg ? cf.argExprs.get(sqlRule.sqlArg) : null;
                            var rv = resolver.resolveArg(sqlArg, fieldVals);
                            if (rv.value() != null) {
                                var sqlRes = sqlExtractor.analyze(rv.value());
                                String intent = sqlRule.intent != null ? sqlRule.intent
                                    : sqlRule.intentFromMethod.getOrDefault(cf.method, sqlRes.intent());
                                if (sqlRes.tables().isEmpty()) {
                                    emitUnresolvedCall(writer, repoId, callerId, fid, cf, "unknown_sql",
                                        simpleName(cf.receiverType) + "." + cf.method, stats);
                                } else {
                                    for (String tbl : sqlRes.tables()) {
                                        emitTableEdge(writer, callerId, fid, cf.line, tbl, intent,
                                            rv.isPartial() ? "partial" : "certain", "static", rv.value(), stats);
                                    }
                                }
                            } else {
                                emitUnresolvedCall(writer, repoId, callerId, fid, cf, "unknown_sql",
                                    simpleName(cf.receiverType) + "." + cf.method, stats);
                            }
                            continue;
                        }

                        // 6. @FeignClient call
                        if (cf.receiverType != null && feignClients.containsKey(cf.receiverType)) {
                            AnnotationFact fc = feignClients.get(cf.receiverType);
                            TypeFact feignType = typesByFqn.get(cf.receiverType);
                            String svcName = resolver.resolveStringTemplate(
                                strOrNull(fc.args.getOrDefault("name", fc.args.get("value")))).value();
                            String basePath = strOrNull(fc.args.get("path"));
                            MethodFact targetMethod = findMethodByName(feignType, cf.method, cf.argExprs.size());
                            if (targetMethod != null) {
                                var mappings = extractMethodMappings(targetMethod, feignType, typesByFqn, resolver, rules);
                                for (var em : mappings) {
                                    String fullPath = joinPaths(basePath != null ? basePath : "", em.path());
                                    for (String hm : em.httpMethods()) {
                                        emitHttpSink(writer, callerId, fid, cf.line, hm, fullPath, svcName,
                                            "high", "static", "@FeignClient " + simpleName(cf.receiverType) + "." + cf.method);
                                    }
                                }
                            }
                            continue;
                        }

                        // 7. Spring Data JpaRepository call
                        if (cf.receiverType != null && jpaRepoEntity.containsKey(cf.receiverType)) {
                            String entityFqn = jpaRepoEntity.get(cf.receiverType);
                            String tableName = entityTableByFqn.getOrDefault(entityFqn, toSnakeCase(simpleName(entityFqn)));
                            TypeFact repoType = typesByFqn.get(cf.receiverType);
                            MethodFact repoMethod = findMethodByName(repoType, cf.method, cf.argExprs.size());
                            String intent = inferJpaIntent(cf.method, repoMethod);
                            if (repoMethod != null) {
                                AnnotationFact qAnn = findAnnotation(repoMethod, "Query");
                                if (qAnn != null) {
                                    String qText = strOrNull(qAnn.args.get("value"));
                                    var sqlRes = sqlExtractor.analyze(qText);
                                    if (!sqlRes.tables().isEmpty()) {
                                        for (String t : sqlRes.tables()) {
                                            emitTableEdge(writer, callerId, fid, cf.line, t, intent, "certain", "static", qText, stats);
                                        }
                                        continue;
                                    }
                                }
                            }
                            emitTableEdge(writer, callerId, fid, cf.line, tableName, intent, "certain", "static",
                                simpleName(cf.receiverType) + "." + cf.method, stats);
                            continue;
                        }

                        // 8. MyBatis Mapper call
                        if (cf.receiverType != null && mybatisMappers.containsKey(cf.receiverType)) {
                            MyBatisMapperFact mapper = mybatisMappers.get(cf.receiverType);
                            mapper.statements.stream()
                                .filter(s -> s.id.equals(cf.method))
                                .forEach(stmt -> {
                                    String intent = "select".equals(stmt.kind) ? "read" : "write";
                                    for (String tbl : stmt.tables) {
                                        try {
                                            emitTableEdge(writer, callerId, fid, cf.line, tbl, intent,
                                                "certain", "static", "MyBatis " + mapper.namespace + "#" + stmt.id, stats);
                                        } catch (SQLException ignored) {}
                                    }
                                });
                            continue;
                        }

                        // 9. Inferred internal wrapper
                        String wKey = cf.receiverType + "#" + cf.method;
                        if (inferredWrappers.containsKey(wKey)) {
                            InferredWrapper iw = inferredWrappers.get(wKey);
                            ArgExpr arg = cf.argExprs.size() > iw.paramIndex() ? cf.argExprs.get(iw.paramIndex()) : null;
                            var rv = resolver.resolveArg(arg, fieldVals);
                            if ("http".equals(iw.kind()) && rv.value() != null) {
                                emitHttpSink(writer, callerId, fid, cf.line, iw.httpMethod(), rv.value(), null,
                                    rv.isPartial() ? "partial" : "high", "static", "Inferred wrapper " + cf.method);
                            } else if ("sql".equals(iw.kind()) && rv.value() != null) {
                                var sqlRes = sqlExtractor.analyze(rv.value());
                                for (String t : sqlRes.tables()) {
                                    emitTableEdge(writer, callerId, fid, cf.line, t,
                                        iw.intent() != null ? iw.intent() : sqlRes.intent(),
                                        "high", "static", rv.value(), stats);
                                }
                            } else if ("messaging".equals(iw.kind()) && rv.value() != null) {
                                long tId = writer.upsertNode(null, "TOPIC", "kafka:" + rv.value(), rv.value(),
                                    Map.of("broker", "kafka"), null, null);
                                long eId = writer.upsertEdge(callerId, tId, "PUBLISHES", "high", "static", Map.of());
                                if (fid != null) writer.addEvidence(eId, fid, cf.line, "Inferred wrapper " + cf.method);
                            }
                        }

                        // 10. Internal method call (CALLS edge)
                        if (cf.receiverType != null && typesByFqn.containsKey(cf.receiverType)) {
                            List<TypeFact> targets = resolveCallTargets(cf.receiverType, tf, typesByFqn, beansByType);
                            String conf = targets.size() > 1 ? "ambiguous" : "certain";
                            for (TypeFact targetType : targets) {
                                MethodFact targetMethod = findMethodByName(targetType, cf.method, cf.argExprs.size());
                                if (targetMethod != null) {
                                    Long dstId = methodNodeIds.get(targetType.fqn + "#" + targetMethod.sig);
                                    if (dstId != null && !dstId.equals(callerId)) {
                                        long eId = writer.upsertEdge(callerId, dstId, "CALLS", conf, "static", Map.of());
                                        if (fid != null) writer.addEvidence(eId, fid, cf.line, cf.receiverExpr + "." + cf.method);
                                    }
                                }
                            }
                        } else if (cf.receiverType != null && isInterestingExternalType(cf.receiverType)) {
                            // Unclassified external client call -> record in unresolved for coverage report
                            emitUnresolvedCall(writer, repoId, callerId, fid, cf, "unknown_callee",
                                cf.receiverType + "." + cf.method, stats);
                        }
                    }
                }
            }
        });

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("endpoints", stats[0]);
        result.put("jobs", stats[1]);
        result.put("listeners", stats[2]);
        result.put("tables", stats[3]);
        result.put("unresolved", stats[4]);
        return result;
    }

    private void emitHttpSink(TracemapStore.GraphWriter writer, long callerId, Long fid, int line,
                              String httpMethod, String url, String serviceHint,
                              String confidence, String source, String snippet) throws SQLException {
        String hm = httpMethod != null ? httpMethod.toUpperCase(Locale.ROOT) : "GET";
        String key = (serviceHint != null ? serviceHint : "?") + ":" + hm + ":" + url;
        String name = hm + " " + url;
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("httpMethod", hm);
        attrs.put("url", url);
        if (serviceHint != null) attrs.put("serviceHint", serviceHint);
        long extId = writer.upsertNode(null, "EXTERNAL_ENDPOINT", key, name, attrs, null, null);
        long eId = writer.upsertEdge(callerId, extId, "HTTP_CALL", confidence, source,
            Map.of("httpMethod", hm, "url", url));
        if (fid != null) writer.addEvidence(eId, fid, line, snippet);
    }

    private void emitTableEdge(TracemapStore.GraphWriter writer, long callerId, Long fid, int line,
                               String table, String intent, String confidence, String source,
                               String snippet, int[] stats) throws SQLException {
        long tId = writer.upsertNode(null, "TABLE", table.toLowerCase(Locale.ROOT), table, Map.of(), null, null);
        String edgeKind = "write".equalsIgnoreCase(intent) ? "WRITES" : "READS";
        long eId = writer.upsertEdge(callerId, tId, edgeKind, confidence, source, Map.of());
        if (fid != null) writer.addEvidence(eId, fid, line, snippet);
        stats[3]++;
    }

    private void emitUnresolvedCall(TracemapStore.GraphWriter writer, long repoId, long callerId, Long fid,
                                    CallFact cf, String category, String patternKey, int[] stats) throws SQLException {
        String label = cf.receiverExpr + "." + cf.method + "(...)";
        String uKey = "unresolved:" + repoId + ":" + callerId + ":" + cf.line + ":" + patternKey;
        long uId = writer.upsertNode(repoId, "UNRESOLVED", uKey, label,
            Map.of("category", category, "patternKey", patternKey), fid, cf.line);
        long eId = writer.upsertEdge(callerId, uId, "CALLS", "unresolved", "static", Map.of());
        if (fid != null) writer.addEvidence(eId, fid, cf.line, label);
        writer.addUnresolved(repoId, callerId, fid, cf.line, category, patternKey,
            Map.of("receiverType", String.valueOf(cf.receiverType), "method", cf.method));
        stats[4]++;
    }

    // ---- Wrapper Inference (Stage 7) ----

    private Map<String, InferredWrapper> inferWrappers(Map<String, TypeFact> typesByFqn, RuleSet rules) {
        Map<String, InferredWrapper> wrappers = new LinkedHashMap<>();
        boolean changed = true;
        int iterations = 0;
        while (changed && iterations++ < 5) {
            changed = false;
            for (TypeFact tf : typesByFqn.values()) {
                for (MethodFact mf : tf.methods) {
                    String key = tf.fqn + "#" + mf.name;
                    if (wrappers.containsKey(key)) continue;
                    for (CallFact cf : mf.calls) {
                        RuleSet.HttpClientRule hr = matchHttpRule(rules, cf);
                        if (hr != null && cf.argExprs.size() > hr.urlArg) {
                            Integer pIdx = findParamIndex(cf.argExprs.get(hr.urlArg));
                            if (pIdx != null) {
                                wrappers.put(key, new InferredWrapper("http", pIdx, resolveHttpMethod(hr, cf), null));
                                changed = true;
                                break;
                            }
                        }
                        RuleSet.SqlRule sr = matchSqlRule(rules, cf);
                        if (sr != null && cf.argExprs.size() > sr.sqlArg) {
                            Integer pIdx = findParamIndex(cf.argExprs.get(sr.sqlArg));
                            if (pIdx != null) {
                                String intent = sr.intent != null ? sr.intent : sr.intentFromMethod.get(cf.method);
                                wrappers.put(key, new InferredWrapper("sql", pIdx, null, intent));
                                changed = true;
                                break;
                            }
                        }
                        RuleSet.MessagingRule mr = matchMessagingRule(rules, cf);
                        if (mr != null && cf.argExprs.size() > mr.topicArg) {
                            Integer pIdx = findParamIndex(cf.argExprs.get(mr.topicArg));
                            if (pIdx != null) {
                                wrappers.put(key, new InferredWrapper("messaging", pIdx, null, null));
                                changed = true;
                                break;
                            }
                        }
                        String targetKey = cf.receiverType + "#" + cf.method;
                        if (wrappers.containsKey(targetKey)) {
                            InferredWrapper inner = wrappers.get(targetKey);
                            if (cf.argExprs.size() > inner.paramIndex()) {
                                Integer pIdx = findParamIndex(cf.argExprs.get(inner.paramIndex()));
                                if (pIdx != null) {
                                    wrappers.put(key, new InferredWrapper(inner.kind(), pIdx, inner.httpMethod(), inner.intent()));
                                    changed = true;
                                    break;
                                }
                            }
                        }
                    }
                }
            }
        }
        return wrappers;
    }

    private Integer findParamIndex(ArgExpr ae) {
        if (ae == null) return null;
        if ("param".equals(ae.kind) && ae.paramIndex != null) return ae.paramIndex;
        if ("concat".equals(ae.kind)) {
            for (ArgExpr p : ae.parts) {
                Integer idx = findParamIndex(p);
                if (idx != null) return idx;
            }
        }
        return null;
    }

    // ---- Entrypoint & Meta-annotation helpers ----

    private record ControllerMeta(boolean isController, String basePath) {}
    private record EndpointMapping(List<String> httpMethods, String path) {}

    private ControllerMeta resolveControllerMeta(TypeFact tf, Map<String, TypeFact> typesByFqn,
                                                 RuleSet rules, ValueResolver resolver) {
        return resolveControllerMeta(tf, typesByFqn, rules, resolver, new HashSet<>());
    }

    private ControllerMeta resolveControllerMeta(TypeFact tf, Map<String, TypeFact> typesByFqn,
                                                 RuleSet rules, ValueResolver resolver,
                                                 Set<String> visitedTypes) {
        if (tf == null || !visitedTypes.add(tf.fqn)) {
            return new ControllerMeta(false, "");
        }
        boolean isCtrl = false;
        String basePath = "";

        // Check direct annotations + meta-annotations (up to depth 3)
        Deque<AnnotationFact> queue = new ArrayDeque<>(tf.annotations);
        Set<String> visited = new HashSet<>();
        int depth = 0;
        while (!queue.isEmpty() && depth++ < 20) {
            AnnotationFact af = queue.poll();
            if ("RestController".equals(af.simpleName) || "Controller".equals(af.simpleName)) {
                isCtrl = true;
            }
            if ("RequestMapping".equals(af.simpleName)) {
                String p = extractFirstPath(af, resolver);
                if (!p.isEmpty()) basePath = p;
            }
            for (RuleSet.EntrypointRule er : rules.entrypoints) {
                if ("http".equals(er.kind) && er.annotation != null
                    && (er.annotation.equals(af.fqn) || er.annotation.endsWith("." + af.simpleName))) {
                    isCtrl = true;
                    String p = extractAttrPath(af, er.pathAttr, resolver);
                    if (!p.isEmpty()) basePath = p;
                }
            }
            // Walk meta-annotation definition if present in repo
            if (af.fqn != null && visited.add(af.fqn) && typesByFqn.containsKey(af.fqn)) {
                TypeFact metaType = typesByFqn.get(af.fqn);
                queue.addAll(metaType.annotations);
            }
        }

        // Inherited @RequestMapping from superclass
        if (basePath.isEmpty() && tf.extendsType != null && typesByFqn.containsKey(tf.extendsType)) {
            ControllerMeta parentMeta = resolveControllerMeta(
                typesByFqn.get(tf.extendsType), typesByFqn, rules, resolver, visitedTypes);
            if (!parentMeta.basePath().isEmpty()) basePath = parentMeta.basePath();
        }

        return new ControllerMeta(isCtrl, basePath);
    }

    private List<EndpointMapping> extractMethodMappings(MethodFact mf, TypeFact owner,
                                                        Map<String, TypeFact> typesByFqn,
                                                        ValueResolver resolver, RuleSet rules) {
        List<EndpointMapping> list = new ArrayList<>();
        collectMappingsFromAnnotations(mf.annotations, resolver, rules, list);
        // Check implemented interfaces (e.g. OpenAPI generated PricingApi)
        if (list.isEmpty()) {
            for (String ifaceFqn : owner.implementsTypes) {
                TypeFact iface = typesByFqn.get(ifaceFqn);
                if (iface != null) {
                    MethodFact im = findMethodByName(iface, mf.name, mf.params.size());
                    if (im != null) {
                        collectMappingsFromAnnotations(im.annotations, resolver, rules, list);
                    }
                }
            }
        }
        return list;
    }

    private void collectMappingsFromAnnotations(List<AnnotationFact> anns, ValueResolver resolver,
                                                RuleSet rules, List<EndpointMapping> out) {
        for (AnnotationFact af : anns) {
            if (!SPRING_HTTP_METHODS.contains(af.simpleName)) continue;
            String path = extractFirstPath(af, resolver);
            List<String> methods = switch (af.simpleName) {
                case "GetMapping" -> List.of("GET");
                case "PostMapping" -> List.of("POST");
                case "PutMapping" -> List.of("PUT");
                case "DeleteMapping" -> List.of("DELETE");
                case "PatchMapping" -> List.of("PATCH");
                default -> {
                    Object mObj = af.args.get("method");
                    if (mObj == null) yield List.of("GET");
                    String ms = String.valueOf(mObj).toUpperCase(Locale.ROOT);
                    List<String> msList = new ArrayList<>();
                    for (String m : List.of("GET", "POST", "PUT", "DELETE", "PATCH")) {
                        if (ms.contains(m)) msList.add(m);
                    }
                    yield msList.isEmpty() ? List.of("GET") : msList;
                }
            };
            out.add(new EndpointMapping(methods, path));
        }
    }

    private String extractFirstPath(AnnotationFact af, ValueResolver resolver) {
        String p = extractAttrPath(af, "value", resolver);
        if (p.isEmpty()) p = extractAttrPath(af, "path", resolver);
        return p;
    }

    private String extractAttrPath(AnnotationFact af, String attr, ValueResolver resolver) {
        Object v = af.args.get(attr);
        if (v == null) return "";
        if (v instanceof List<?> l && !l.isEmpty()) v = l.get(0);
        String raw = String.valueOf(v);
        var rv = resolver.resolveStringTemplate(raw);
        return rv.value() != null ? rv.value() : raw;
    }

    private List<String> extractTopics(AnnotationFact af, ValueResolver resolver) {
        Object v = af.args.getOrDefault("topics", af.args.getOrDefault("queues", af.args.get("value")));
        List<String> out = new ArrayList<>();
        if (v instanceof List<?> l) {
            for (Object item : l) {
                var rv = resolver.resolveStringTemplate(String.valueOf(item));
                if (rv.value() != null) out.add(rv.value());
            }
        } else if (v != null) {
            var rv = resolver.resolveStringTemplate(String.valueOf(v));
            if (rv.value() != null) out.add(rv.value());
        }
        return out;
    }

    // ---- Call & Bean wiring helpers ----

    private List<TypeFact> resolveCallTargets(String receiverType, TypeFact callerType,
                                              Map<String, TypeFact> typesByFqn,
                                              Map<String, List<TypeFact>> beansByType) {
        TypeFact direct = typesByFqn.get(receiverType);
        if (direct != null && !"interface".equals(direct.kind)) {
            return List.of(direct);
        }
        List<TypeFact> candidates = beansByType.getOrDefault(receiverType, List.of());
        if (candidates.size() <= 1) return candidates;

        // Apply @Primary
        List<TypeFact> primary = candidates.stream().filter(c -> hasAnnotation(c, "Primary")).toList();
        if (primary.size() == 1) return primary;

        // Apply @Qualifier from caller field
        for (FieldFact ff : callerType.fields) {
            if (receiverType.equals(ff.type) && ff.qualifier != null) {
                for (TypeFact c : candidates) {
                    if (simpleName(c.fqn).equalsIgnoreCase(ff.qualifier)) {
                        return List.of(c);
                    }
                }
            }
        }
        return candidates;
    }

    private MethodFact findMethodByName(TypeFact tf, String name, int argCount) {
        if (tf == null) return null;
        MethodFact fallback = null;
        for (MethodFact mf : tf.methods) {
            if (mf.name.equals(name)) {
                if (mf.params.size() == argCount) return mf;
                fallback = mf;
            }
        }
        return fallback;
    }

    private RuleSet.OverrideRule findOverride(RuleSet rules, String callSiteKey) {
        for (RuleSet.OverrideRule r : rules.overrides) {
            if (callSiteKey.equals(r.callSite)) return r;
        }
        return null;
    }

    private RuleSet.HttpClientRule matchHttpRule(RuleSet rules, CallFact cf) {
        for (RuleSet.HttpClientRule r : rules.httpClients) {
            if (r.match != null && r.match.matches(cf.receiverType, cf.method)) return r;
        }
        return null;
    }

    private RuleSet.MessagingRule matchMessagingRule(RuleSet rules, CallFact cf) {
        for (RuleSet.MessagingRule r : rules.messaging) {
            if (r.match != null && r.match.matches(cf.receiverType, cf.method)) return r;
        }
        return null;
    }

    private RuleSet.SqlRule matchSqlRule(RuleSet rules, CallFact cf) {
        for (RuleSet.SqlRule r : rules.sql) {
            if (r.match != null && r.match.matches(cf.receiverType, cf.method)) return r;
        }
        return null;
    }

    private String resolveHttpMethod(RuleSet.HttpClientRule r, CallFact cf) {
        if (r.httpMethod != null) return r.httpMethod;
        if ("method_name".equals(r.httpMethodFrom)) return cf.method.toUpperCase(Locale.ROOT);
        if (r.httpMethodArg != null && cf.argExprs.size() > r.httpMethodArg) {
            String raw = cf.argExprs.get(r.httpMethodArg).value;
            if (raw != null) {
                for (String m : List.of("GET", "POST", "PUT", "DELETE", "PATCH")) {
                    if (raw.toUpperCase(Locale.ROOT).contains(m)) return m;
                }
            }
        }
        return "GET";
    }

    private static boolean isInterestingExternalType(String fqn) {
        if (fqn == null || fqn.equals("this") || fqn.contains("(") || fqn.contains(" ") || fqn.contains("\n")) {
            return false;
        }
        if (fqn.startsWith("java.") || fqn.startsWith("javax.") || fqn.startsWith("jakarta.")
            || fqn.startsWith("org.slf4j.") || fqn.startsWith("org.springframework.")
            || fqn.startsWith("reactor.") || fqn.startsWith("io.projectreactor.")) {
            return false;
        }
        return fqn.contains("Client") || fqn.contains("Http") || fqn.contains("Bus") || fqn.contains("Dao");
    }

    private static boolean isBean(TypeFact tf) {
        for (AnnotationFact af : tf.annotations) {
            if (BEAN_ANNOTATIONS.contains(af.simpleName)) return true;
        }
        return false;
    }

    private static boolean hasAnnotation(TypeFact tf, String simpleName) {
        return findAnnotation(tf, simpleName) != null;
    }

    private static AnnotationFact findAnnotation(TypeFact tf, String simpleName) {
        for (AnnotationFact af : tf.annotations) {
            if (simpleName.equals(af.simpleName)) return af;
        }
        return null;
    }

    private static AnnotationFact findAnnotation(MethodFact mf, String simpleName) {
        for (AnnotationFact af : mf.annotations) {
            if (simpleName.equals(af.simpleName)) return af;
        }
        return null;
    }

    private static String extractTableName(TypeFact tf) {
        AnnotationFact tbl = findAnnotation(tf, "Table");
        if (tbl != null && tbl.args.get("name") != null) {
            return String.valueOf(tbl.args.get("name"));
        }
        return toSnakeCase(simpleName(tf.fqn));
    }

    private static String inferJpaIntent(String methodName, MethodFact mf) {
        if (mf != null && findAnnotation(mf, "Modifying") != null) return "write";
        String lower = methodName.toLowerCase(Locale.ROOT);
        if (lower.startsWith("save") || lower.startsWith("delete") || lower.startsWith("remove")
            || lower.startsWith("update") || lower.startsWith("insert")) {
            return "write";
        }
        return "read";
    }

    private static String joinPaths(String base, String sub) {
        String b = base == null ? "" : base.trim();
        String s = sub == null ? "" : sub.trim();
        String combined = (b + "/" + s).replaceAll("/+", "/");
        if (!combined.startsWith("/")) combined = "/" + combined;
        if (combined.length() > 1 && combined.endsWith("/")) combined = combined.substring(0, combined.length() - 1);
        return combined;
    }

    private static String toSnakeCase(String name) {
        return name.replaceAll("([a-z])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT);
    }

    private static String simpleName(String fqn) {
        if (fqn == null) return "";
        int idx = fqn.lastIndexOf('.');
        return idx >= 0 ? fqn.substring(idx + 1) : fqn;
    }

    private static String strOrNull(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
