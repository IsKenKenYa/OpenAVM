# SPDX-License-Identifier: AGPL-3.0-only
# Build both adapters from the same pinned GSI inventory. Only validated
# identifiers and decimal integers can reach the generated C/Rust tokens.
BEGIN {
    FS = "\t"
    if (lang == "rust") print "["
    else if (lang != "c") exit 1
}
{
    sub(/\r$/, "")
    if (NF != 8 || $1 !~ /^com[.]android[.][a-z0-9_]+([.][a-z0-9_]+)*$/ ||
        length($1) > 80 || seen[$1]++ || $2 !~ /^[1-9][0-9]*$/ || length($2) > 10 ||
        ($3 != "SYSTEM" && $3 != "SYSTEM_EXT") || $4 !~ /^[1-9][0-9]*$/ ||
        $4 > 134217728 || $5 !~ /^16384$/ || $6 !~ /^[1-9][0-9]*$/ ||
        $6 % 4096 || $5 + $6 > $4 || $7 != ($1 == "com.android.virt" ? "erofs" : "ext4") ||
        ($8 != "apex" && $8 != "capex")) {
        print "Unexpected APEX inventory row " NR > "/dev/stderr"
        exit 1
    }
    extended = ($3 == "SYSTEM_EXT")
    extensions += extended
    compressed += ($8 == "capex")
    early = ($1 ~ /^com[.]android[.](runtime|i18n|tzdata|sdkext|art|os[.]statsd)$/)
    if (early && !extended) initial++
    if (lang == "rust") printf "    (%s, %s),\n", $4, $6
    else printf "    APEX(\"%s\", \"%s\", %d, %s, %s, %s, \"%s\", %d),\n", \
                $1, $2, extended, $4, $5, $6, $7, early
}
END {
    if (NR != 44 || initial != 6 || extensions != 6 || compressed != 28 || !seen["com.android.virt"]) {
        print "Unexpected Android 17 APEX inventory" > "/dev/stderr"
        exit 1
    }
    if (lang == "rust") print "]"
}
