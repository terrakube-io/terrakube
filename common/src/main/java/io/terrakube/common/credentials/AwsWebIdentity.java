package io.terrakube.common.credentials;

/** A step-scoped identity sent from the API to its executor. */
public record AwsWebIdentity(String roleArn, String token) {
    private static final java.util.regex.Pattern ROLE_ARN = java.util.regex.Pattern.compile(
            "arn:aws(?:-[a-z0-9-]+)?:iam::[0-9]{12}:role/(?:[!-~]+/)?[A-Za-z0-9_+=,.@-]{1,64}");

    private static final java.util.regex.Pattern PROVIDER_TAG = java.util.regex.Pattern.compile("[A-Za-z0-9_]{1,128}");

    public static boolean isProviderTag(String tag) {
        return tag != null && !tag.equals("TYPE") && PROVIDER_TAG.matcher(tag).matches();
    }

    public static boolean isRoleArn(String arn) {
        return arn != null && ROLE_ARN.matcher(arn).matches();
    }

    @Override
    public String toString() {
        return "AwsWebIdentity[redacted]";
    }
}
