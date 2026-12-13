package io.terrakube.api.plugin.token.dynamic;

import io.terrakube.common.credentials.AwsWebIdentity;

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
            if (!key.equals(AUTH) && !key.startsWith(AUTH + "_")) {
                return;
            }
            String flag = value == null ? "" : value.trim();
            if ("false".equalsIgnoreCase(flag)) {
                return;
            }
            if (!"true".equalsIgnoreCase(flag)) {
                throw new DynamicCredentialsException("Expected true or false for " + displayKey(key));
            }
            String tag = key.equals(AUTH) ? "" : key.substring(AUTH.length() + 1);
            // TYPE is reserved by the multiple-provider configuration convention.
            if (!key.equals(AUTH) && (!TAG.matcher(tag).matches() || tag.equals("TYPE"))) {
                throw new DynamicCredentialsException("Invalid AWS dynamic credentials tag in " + displayKey(key));
            }
            tags.add(tag);
        });
        return tags;
    }

    private static String displayKey(String key) {
        return key.substring(0, Math.min(key.length(), 80)).replaceAll("[^A-Za-z0-9_-]", "?");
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
        validateRole(tag, role);
        String audience = setting(env, tag, "WORKLOAD_IDENTITY_AUDIENCE");
        return new TfcAwsCredentials(role, audience == null ? "aws.workload.identity" : audience);
    }

    static void validateRole(String tag, String role) {
        if (!AwsWebIdentity.isRoleArn(role)) {
            throw new DynamicCredentialsException("Invalid AWS IAM role ARN for "
                    + (tag.isEmpty() ? "the default provider" : "tag " + displayKey(tag)));
        }
    }

    private static String setting(Map<String, String> env, String tag, String name) {
        String value = env.get("TFC_AWS_" + name + (tag.isEmpty() ? "" : "_" + tag));
        if (value == null || value.isBlank()) {
            value = env.get("TFC_DEFAULT_AWS_" + name);
        }
        return value == null || value.isBlank() ? null : value;
    }
}
