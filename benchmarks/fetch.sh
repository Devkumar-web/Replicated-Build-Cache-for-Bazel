#!/usr/bin/env bash
set -euo pipefail
dir=${1:?provide a new tools directory}
mkdir "$dir"
mkdir "$dir/dist"
fetch() {
    curl --fail --location --retry 3 --silent --show-error "$1" -o "$dir/$2"
    echo "$3  $dir/$2" | sha256sum --check
}
fetch https://releases.bazel.build/6.5.0/release/bazel-6.5.0-linux-x86_64 bazel a40ac69263440761199fcb8da47ad4e3f328cbe79ffbf4ecc14e5ba252857307
fetch https://github.com/buchgr/bazel-remote/releases/download/v2.5.1/bazel-remote-2.5.1-linux-amd64 bazel-remote 4a5c0a18f4e3785a85677e5a35697eb6f357de8e08666114efb072e26b31d9c7
fetch https://mirror.bazel.build/github.com/bazelbuild/rules_cc/releases/download/0.0.2/rules_cc-0.0.2.tar.gz dist/rules_cc-0.0.2.tar.gz 58bff40957ace85c2de21ebfc72e53ed3a0d33af8cc20abd0ceec55c63be7de2
fetch https://github.com/bazelbuild/rules_java/releases/download/5.5.1/rules_java-5.5.1.tar.gz dist/rules_java-5.5.1.tar.gz 73b88f34dc251bce7bc6c472eb386a6c2b312ed5b473c81fe46855c248f792e0
chmod +x "$dir/bazel" "$dir/bazel-remote"
