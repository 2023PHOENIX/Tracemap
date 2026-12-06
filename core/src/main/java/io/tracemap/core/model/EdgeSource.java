package io.tracemap.core.model;

public enum EdgeSource {
    @SuppressWarnings("java:S115")
    static_analysis("static"),
    rule("rule"),
    declared("declared"),
    observed("observed"),
    ai_approved("ai_approved");

    private final String dbValue;

    EdgeSource(String dbValue) {
        this.dbValue = dbValue;
    }

    public String dbValue() {
        return dbValue;
    }
}
