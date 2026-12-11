package io.terrakube.api.plugin.token.dynamic;

import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** HCP Terraform AWS settings for an untagged provider or a case-sensitive configuration tag. */
public record TfcAwsCredentials(String roleArn, String audience) {
    private static final String AUTH = "TFC_AWS_PROVIDER_AUTH";
    private static final Pattern TAG = Pattern.compile("[A-Za-z0-9_]+");

    public static Set<String> enabledTags(Map<String, String> env) {
        Set<String> tags = new TreeSet<>();
        env.forEach((key, value) -> {
            if (Boolean.parseBoolean(value)) {
                if (key.equals(AUTH)) {
                    tags.add("");
                } else if (key.startsWith(AUTH + "_")) {
                    String tag = key.substring(AUTH.length() + 1);
                    if (!TAG.matcher(tag).matches() || tag.equals("TYPE")) {
                        throw new DynamicCredentialsException("Invalid AWS dynamic credentials configuration tag");
                    }
                    tags.add(tag);
                }
            }
        });
        return tags;
    }

    static TfcAwsCredentials resolve(Map<String, String> env, String tag, String phase) {
        String role = switch (phase) {
            case "plan" -> setting(env, tag, "PLAN_ROLE_ARN");
            case "apply" -> setting(env, tag, "APPLY_ROLE_ARN");
            case null -> null;
            default -> throw new IllegalArgumentException("Invalid run phase: " + phase);
        };
        if (role == null) {
            role = setting(env, tag, "RUN_ROLE_ARN");
        }
        if (role == null) {
            throw new DynamicCredentialsException("Missing AWS dynamic credentials role for "
                    + (tag.isEmpty() ? "the default provider" : "tag " + tag)
                    + (phase == null ? "" : " during " + phase));
        }
        String audience = setting(env, tag, "WORKLOAD_IDENTITY_AUDIENCE");
        return new TfcAwsCredentials(role, audience == null ? "aws.workload.identity" : audience);
    }

    private static String setting(Map<String, String> env, String tag, String name) {
        String value = env.get("TFC_AWS_" + name + (tag.isEmpty() ? "" : "_" + tag));
        if (value == null || value.isBlank()) {
            value = env.get("TFC_DEFAULT_AWS_" + name);
        }
        return value == null || value.isBlank() ? null : value;
    }
}
