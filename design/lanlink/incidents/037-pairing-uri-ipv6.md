# 037 · Pairing URI IPv6 round trip

QC found that encoded IPv6 host values were not decoded before validation. Guarded by the IPv6 assertion in `pairing_uri_round_trip`. Status: open until green verification.
