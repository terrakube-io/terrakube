package io.terrakube.common.credentials;

/** A step-scoped identity sent from the API to its executor. */
public record AwsWebIdentity(String roleArn, String token) {
    @Override
    public String toString() {
        return "AwsWebIdentity[redacted]";
    }
}
