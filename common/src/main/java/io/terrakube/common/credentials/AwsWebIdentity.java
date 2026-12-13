package io.terrakube.common.credentials;

/** A step-scoped identity sent from the API to its executor. */
public record AwsWebIdentity(String roleArn, String token) {
    private static final java.util.regex.Pattern ROLE_ARN = java.util.regex.Pattern.compile(
            "arn:aws(?:-[a-z0-9-]+)?:iam::[0-9]{12}:role/(?:[!-~]+/)?[A-Za-z0-9_+=,.@-]{1,64}");

    public static boolean isRoleArn(String arn) {
        return arn != null && ROLE_ARN.matcher(arn).matches();
    }

    @Override
    public String toString() {
        return "AwsWebIdentity[redacted]";
    }
}
