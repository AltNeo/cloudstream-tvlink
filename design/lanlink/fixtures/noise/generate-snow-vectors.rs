use serde_json::{json, Value};
use snow::{params::NoiseParams, Builder};
use std::fs;

fn decode(value: &Value) -> Vec<u8> {
    hex::decode(value.as_str().expect("hex field")).expect("valid hex")
}

fn optional_bytes(vector: &Value, key: &str) -> Option<Vec<u8>> {
    vector.get(key).filter(|v| !v.is_null()).map(decode)
}

fn run_vector(vector: &Value, compare_corpus: bool) -> Value {
    let name = vector["protocol_name"].as_str().expect("protocol name");
    let params: NoiseParams = name.parse().expect("supported Noise name");
    let mut initiator = Builder::new(params.clone());
    let mut responder = Builder::new(params);
    let i_psks = vector.get("init_psks").and_then(Value::as_array).cloned().unwrap_or_default();
    let r_psks = vector.get("resp_psks").and_then(Value::as_array).cloned().unwrap_or_default();
    let i_psk: Option<[u8; 32]> = if name == "Noise_XXpsk3_25519_ChaChaPoly_SHA256" {
        Some(decode(&i_psks[0]).try_into().expect("32-byte initiator PSK"))
    } else { None };
    let r_psk: Option<[u8; 32]> = if name == "Noise_XXpsk3_25519_ChaChaPoly_SHA256" {
        Some(decode(&r_psks[0]).try_into().expect("32-byte responder PSK"))
    } else { None };
    if let Some(psk) = i_psk.as_ref() { initiator = initiator.psk(3, psk).expect("PSK position 3"); }
    if let Some(psk) = r_psk.as_ref() { responder = responder.psk(3, psk).expect("PSK position 3"); }
    let i_static = optional_bytes(vector, "init_static");
    let i_ephemeral = optional_bytes(vector, "init_ephemeral");
    let i_remote = optional_bytes(vector, "init_remote_static");
    let r_static = optional_bytes(vector, "resp_static");
    let r_ephemeral = optional_bytes(vector, "resp_ephemeral");
    let r_remote = optional_bytes(vector, "resp_remote_static");
    let i_prologue = decode(&vector["init_prologue"]);
    let r_prologue = decode(&vector["resp_prologue"]);
    if let Some(key) = i_static.as_deref() { initiator = initiator.local_private_key(key).expect("initiator static"); }
    if let Some(key) = i_remote.as_deref() { initiator = initiator.remote_public_key(key).expect("initiator remote static"); }
    if let Some(key) = i_ephemeral.as_deref() { initiator = initiator.fixed_ephemeral_key_for_testing_only(key); }
    if let Some(key) = r_static.as_deref() { responder = responder.local_private_key(key).expect("responder static"); }
    if let Some(key) = r_remote.as_deref() { responder = responder.remote_public_key(key).expect("responder remote static"); }
    if let Some(key) = r_ephemeral.as_deref() { responder = responder.fixed_ephemeral_key_for_testing_only(key); }
    let mut init = initiator.prologue(&i_prologue).expect("initiator prologue").build_initiator().expect("initiator state");
    let mut resp = responder.prologue(&r_prologue).expect("responder prologue").build_responder().expect("responder state");
    let messages = vector["messages"].as_array().expect("messages");
    let mut output = Vec::new();
    let mut index = 0usize;
    let mut send_buffer = vec![0u8; 65535];
    let mut receive_buffer = vec![0u8; 65535];
    while !init.is_handshake_finished() {
        let message = &messages[index];
        let init_sends = index % 2 == 0;
        let (sender, receiver) = if init_sends { (&mut init, &mut resp) } else { (&mut resp, &mut init) };
        let payload = decode(&message["payload"]);
        let written = sender.write_message(&payload, &mut send_buffer).expect("write handshake");
        let ciphertext = send_buffer[..written].to_vec();
        if compare_corpus { assert_eq!(ciphertext, decode(&message["ciphertext"]), "handshake message {index}"); }
        let read = receiver.read_message(&ciphertext, &mut receive_buffer).unwrap_or_else(|e| panic!("read handshake {name} {index}: {e:?}"));
        assert_eq!(&receive_buffer[..read], payload.as_slice(), "handshake plaintext {index}");
        output.push(json!({"phase":"handshake", "direction":if init_sends {"initiator_to_responder"} else {"responder_to_initiator"}, "payload":hex::encode(payload), "ciphertext":hex::encode(ciphertext)}));
        index += 1;
    }
    assert!(resp.is_handshake_finished(), "responder handshake completion");
    let hash = hex::encode(init.get_handshake_hash());
    assert_eq!(init.get_handshake_hash(), resp.get_handshake_hash(), "peer transcript hashes");
    if let Some(expected_hash) = vector.get("handshake_hash").and_then(Value::as_str) {
        if compare_corpus { assert_eq!(hash, expected_hash, "published transcript hash"); }
    }
    let mut init_transport = init.into_transport_mode().expect("initiator transport");
    let mut resp_transport = resp.into_transport_mode().expect("responder transport");
    while index < messages.len() {
        let message = &messages[index];
        let init_sends = index % 2 == 0;
        let (sender, receiver) = if init_sends { (&mut init_transport, &mut resp_transport) } else { (&mut resp_transport, &mut init_transport) };
        let payload = decode(&message["payload"]);
        let written = sender.write_message(&payload, &mut send_buffer).expect("write transport");
        let ciphertext = send_buffer[..written].to_vec();
        if compare_corpus { assert_eq!(ciphertext, decode(&message["ciphertext"]), "transport message {index}"); }
        let read = receiver.read_message(&ciphertext, &mut receive_buffer).expect("read transport");
        assert_eq!(&receive_buffer[..read], payload.as_slice(), "transport plaintext {index}");
        output.push(json!({"phase":"transport", "direction":if init_sends {"initiator_to_responder"} else {"responder_to_initiator"}, "payload":hex::encode(payload), "ciphertext":hex::encode(ciphertext)}));
        index += 1;
    }
    json!({"protocol_name":name, "handshake_hash":hash, "messages":output})
}

fn synthetic_sequence(seed: u8) -> Vec<u8> { (0..32).map(|i| seed.wrapping_add(i)).collect() }

fn generated_xxpsk3() -> Value {
    let psk = synthetic_sequence(0xa0);
    let payloads = [
        ("handshake", "initiator_to_responder", b"fixture initiator hello".as_slice()),
        ("handshake", "responder_to_initiator", b"fixture responder challenge".as_slice()),
        ("handshake", "initiator_to_responder", b"fixture initiator proof".as_slice()),
        ("transport", "responder_to_initiator", b"fixture initial response".as_slice()),
        ("transport", "initiator_to_responder", b"fixture initial request".as_slice()),
    ];
    let vector = json!({
        "protocol_name":"Noise_XXpsk3_25519_ChaChaPoly_SHA256",
        "init_prologue":hex::encode(b"T01 synthetic pairing prologue"),
        "resp_prologue":hex::encode(b"T01 synthetic pairing prologue"),
        "init_psks":[hex::encode(&psk)], "resp_psks":[hex::encode(&psk)],
        "init_static":hex::encode(synthetic_sequence(0x10)),
        "init_ephemeral":hex::encode(synthetic_sequence(0x20)),
        "resp_static":hex::encode(synthetic_sequence(0x30)),
        "resp_ephemeral":hex::encode(synthetic_sequence(0x40)),
        "messages":payloads.iter().map(|(_,_,payload)| json!({"payload":hex::encode(payload)})).collect::<Vec<_>>(),
    });
    let generated = run_vector(&vector, false);
    json!({"protocol_name":vector["protocol_name"], "prologue_initiator":vector["init_prologue"], "prologue_responder":vector["resp_prologue"], "psk_position":3, "synthetic_input_seeds":{"psk":160,"initiator_static":16,"initiator_ephemeral":32,"responder_static":48,"responder_ephemeral":64}, "messages":generated["messages"], "handshake_hash":generated["handshake_hash"]})
}

fn main() {
    let snow: Value = serde_json::from_slice(&fs::read(std::env::var("SNOW_VECTOR_PATH").expect("SNOW_VECTOR_PATH")).expect("pinned Snow corpus")).expect("Snow JSON");
    let snow_ik = snow["vectors"].as_array().unwrap().iter().find(|v| v["protocol_name"] == "Noise_IK_25519_ChaChaPoly_SHA256").expect("published Snow IK").clone();
    let ik_replay = run_vector(&snow_ik, true);
    println!("{}", serde_json::to_string(&json!({"snow_generated_xxpsk3":generated_xxpsk3(), "snow_published_ik":snow_ik, "snow_reproduced_ik":ik_replay})).unwrap());
}
