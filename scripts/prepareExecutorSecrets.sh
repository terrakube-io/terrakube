#!/usr/bin/env bash
# Restore the disposable local credentials consumed on the previous legacy start.
set -euo pipefail
grep -qx 'ExecutorBootstrapAuthEnabled=false' .envExecutor || exit 0
grep -qx 'ExecutorBootstrapAuthEnabled=false' .envApi
umask 077
dir=${TMP_EXECUTOR_DEV_SECRETS:-/tmp/terrakube-executor-secrets}
mkdir -p "$dir"
[[ -O $dir && ! -L $dir ]]
chmod 700 "$dir"
tmp=$(mktemp "$dir/restart.XXXXXX")
trap 'rm -f "$tmp"' EXIT
copy_setting() {
    local line
    line=$(grep -m1 "^$1=" .envApi)
    [[ -n ${line#*=} ]]
    printf '%s=%s\n' "$2" "${line#*=}" >> "$tmp"
}
copy_setting InternalSecret InternalSecret
copy_setting TerrakubeRedisPassword TerrakubeRedisPassword
if grep -qx 'TerraformStateType=AwsTerraformStateImpl' .envExecutor; then
    for kind in State Output; do
        copy_setting AwsStorageAccessKey "AwsTerraform${kind}AccessKey"
        copy_setting AwsStorageSecretKey "AwsTerraform${kind}SecretKey"
    done
fi
if grep -q '^AzureAccountKey=.' .envApi; then
    copy_setting AzureAccountKey AzureAccountKey
    copy_setting AzureAccountKey AzureTerraformStateStorageAccessKey
fi
mv -f "$tmp" "$dir/executor.env"
