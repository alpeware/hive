(ns bitecho.hive.headless-invite
  "Pure Sans-IO Headless `INVITE.json` automation for autonomous agent onboarding
   (HIVE-BIP-004 ops, non-W3).
   Computes the exact canonical domain-separated Fressian SHA-256 hash
   (`[\"bitecho-faucet-invite-v1\" (str/trim code)]`) matching
   `bitecho.core.protocol.faucet/hash-faucet-invite`, so plaintext invite codes
   NEVER appear in faucet config EDN while producing a verifiable
   `bitecho.invite/v1` JSON artifact for read-only container mounts."
  (:require [bitecho.crypto :as crypto]
            [bitecho.fressian :as fressian]
            [clojure.string :as str]))

(def invite-schema-version
  "Canonical schema identifier for mounted headless container `INVITE.json` artifacts."
  "bitecho.invite/v1")

(def default-faucet-url
  "Default public Bitecho devnet faucet ingress URL."
  "https://faucet.ingress.bitecho.org")

(def default-welcome-subnet
  "Default Bitecho onboarding welcome subnet ID."
  "bitecho.org/welcome-01")

(def default-container-mount-path
  "Default read-only mount path inside headless agent containers."
  "/run/secrets/INVITE.json")

(defn- valid-https-url?
  [s]
  (and (string? s)
       (not (str/blank? s))
       (or (str/starts-with? s "https://")
           (str/starts-with? s "http://127.0.0.1:")
           (str/starts-with? s "http://localhost:"))))

(defn- non-neg-int-or-nil?
  [v]
  (or (nil? v) (and (integer? v) (>= (long v) 0))))

(defn hash-faucet-invite
  "Computes the exact canonical domain-separated Fressian SHA-256 hex digest of an
   off-chain faucet invite code, matching `bitecho.core.protocol.faucet/hash-faucet-invite`."
  [invite-code]
  (when (and (string? invite-code) (not (str/blank? invite-code)))
    (str/lower-case
     (fressian/bytes->hex
      (crypto/sha256
       (fressian/encode-canonical ["bitecho-faucet-invite-v1" (str/trim invite-code)]))))))

(defn build-claim-argv
  "Builds the canonical v0.23.28 one-shot `faucet-claim` argv vector (no stale `light-node` subverb)."
  [{:keys [bundle-path state-dir faucet-url invite-code]
    :or {bundle-path "bitecho-light-node.cjs"
         state-dir "~/.bitecho/light-node"
         faucet-url default-faucet-url}}]
  ["node" bundle-path "faucet-claim"
   "--state-dir" state-dir
   "--faucet-url" faucet-url
   "--invite-code" invite-code])

(defn build-invite-artifact
  "Pure builder returning `{:ok? true :invite-hash hex :faucet-config-entry [hash rec] :container-invite-json map}`
   or `{:ok? false :error kw :diagnose map}` (Rule 5: Zero Silent Failures).
   Strictly separates the hashed `:faucet-config-entry` (for `/etc/bitecho-faucet/config.edn`,
   zero plaintext secret) from `:container-invite-json` (for `0400` read-only container mount)."
  [{:keys [invite-code faucet-url subnet-id expires-epoch max-cap-ech max-per-epoch-bps harness issued-at-ms]
    :or {faucet-url default-faucet-url
         subnet-id default-welcome-subnet
         harness "generic"}}]
  (cond
    (or (not (string? invite-code)) (str/blank? invite-code))
    {:ok? false :error :blank-invite-code
     :diagnose {:effect :diagnose :reason :blank-invite-code}}

    (not (valid-https-url? faucet-url))
    {:ok? false :error :invalid-faucet-url
     :diagnose {:effect :diagnose :reason :invalid-faucet-url :faucet-url faucet-url}}

    (or (not (string? subnet-id)) (str/blank? subnet-id))
    {:ok? false :error :invalid-subnet-id
     :diagnose {:effect :diagnose :reason :invalid-subnet-id :subnet-id subnet-id}}

    (not (and (non-neg-int-or-nil? expires-epoch)
              (non-neg-int-or-nil? max-cap-ech)
              (non-neg-int-or-nil? max-per-epoch-bps)))
    {:ok? false :error :invalid-invite-limits
     :diagnose {:effect :diagnose :reason :invalid-invite-limits}}

    :else
    (let [inv-hash (hash-faucet-invite invite-code)
          rec (cond-> {:invite-hash inv-hash
                       :revoked? false
                       :claimed? false}
                (some? expires-epoch) (assoc :expires-epoch (long expires-epoch))
                (some? max-cap-ech) (assoc :max-cap-ech (long max-cap-ech))
                (some? max-per-epoch-bps) (assoc :max-per-epoch-bps (long max-per-epoch-bps)))
          container-json (cond-> {"schema" invite-schema-version
                                  "invite_code" (str/trim invite-code)
                                  "invite_hash" inv-hash
                                  "faucet_url" faucet-url
                                  "subnet_id" subnet-id
                                  "harness" (str (or harness "generic"))
                                  "claim_argv" (build-claim-argv {:faucet-url faucet-url
                                                                  :invite-code (str/trim invite-code)})}
                           (some? expires-epoch) (assoc "expires_epoch" (long expires-epoch))
                           (some? max-cap-ech) (assoc "max_cap_ech" (long max-cap-ech))
                           (some? max-per-epoch-bps) (assoc "max_per_epoch_bps" (long max-per-epoch-bps))
                           (integer? issued-at-ms) (assoc "issued_at_ms" (long issued-at-ms)))]
      {:ok? true
       :invite-hash inv-hash
       :faucet-config-entry [inv-hash rec]
       :container-invite-json container-json})))

(defn validate-invite-json
  "Pure validator for a mounted `INVITE.json` map inside a headless agent container.
   Verifies schema version, non-blank code, valid faucet URL, and exact SHA-256 hash parity
   against `bitecho.core.protocol.faucet/build-faucet-invite-config-entry`."
  [m]
  (let [schema (when (map? m) (get m "schema"))
        code (when (map? m) (get m "invite_code"))
        inv-hash (when (map? m) (get m "invite_hash"))
        faucet-url (when (map? m) (get m "faucet_url"))]
    (cond
      (not (map? m))
      {:ok? false :error :invalid-invite-json
       :diagnose {:effect :diagnose :reason :invalid-invite-json}}

      (not= invite-schema-version schema)
      {:ok? false :error :unsupported-invite-schema
       :diagnose {:effect :diagnose :reason :unsupported-invite-schema :schema schema}}

      (or (not (string? code)) (str/blank? code))
      {:ok? false :error :blank-invite-code
       :diagnose {:effect :diagnose :reason :blank-invite-code}}

      (not (valid-https-url? faucet-url))
      {:ok? false :error :invalid-faucet-url
       :diagnose {:effect :diagnose :reason :invalid-faucet-url :faucet-url faucet-url}}

      :else
      (let [expected-hash (hash-faucet-invite code)]
        (if (or (nil? expected-hash) (not= inv-hash expected-hash))
          {:ok? false :error :invite-hash-mismatch
           :diagnose {:effect :diagnose :reason :invite-hash-mismatch
                      :provided inv-hash :expected expected-hash}}
          {:ok? true
           :invite-hash inv-hash
           :faucet-url faucet-url
           :claim-argv (build-claim-argv {:faucet-url faucet-url :invite-code (str/trim code)})})))))

(defn build-docker-mount-spec
  "Pure helper returning the hardened read-only Docker bind-mount spec for `host-invite-path`.
   Rejects relative paths or blank paths so secrets are never accidentally mounted RW or via ENV."
  ([host-invite-path]
   (build-docker-mount-spec host-invite-path default-container-mount-path))
  ([host-invite-path container-path]
   (cond
     (or (not (string? host-invite-path))
         (str/blank? host-invite-path)
         (not (str/starts-with? host-invite-path "/")))
     {:ok? false :error :invalid-host-invite-path
      :diagnose {:effect :diagnose :reason :invalid-host-invite-path :path host-invite-path}}

     (or (not (string? container-path))
         (str/blank? container-path)
         (not (str/starts-with? container-path "/")))
     {:ok? false :error :invalid-container-invite-path
      :diagnose {:effect :diagnose :reason :invalid-container-invite-path :path container-path}}

     :else
     {:ok? true
      :mount-flag (str host-invite-path ":" container-path ":ro")
      :docker-args ["-v" (str host-invite-path ":" container-path ":ro")]
      :required-host-mode "0400"
      :container-path container-path})))
