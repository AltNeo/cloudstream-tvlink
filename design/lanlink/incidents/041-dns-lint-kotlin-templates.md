# 041 · Resolver lint misses Kotlin templates

QC found that the resolver lint stripped executable Kotlin string-template expressions, allowing resolver calls to evade the check. The regression in `test_forbids_resolver_calls_and_imports_in_codec_and_wrapper` covers ordinary and raw string templates.

Status: open pending green verification.
