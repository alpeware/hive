(ns bitecho.hive.devnet-storage
  "Boundary I/O Adapter (`BitechoDevnetStorage`, implementing the `BitechoTraceStorage`
   adapter specified in `HIVE-BIP-002` §1.3) implementing `datalog.storage/ILogStorage`
   against a live Bitecho devnet light-node daemon (`ctl artifact-get`) with optional
   binary-safe SHA-256-verified HTTPS fallback (`https://ns1.bitecho.org/artifact/v1/blob/<cid>`)."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [datalog.storage :as storage])
  (:import (java.io File)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files)
           (java.security MessageDigest)))

(defn- non-blank
  [s]
  (when (some? s)
    (let [t (str/trim (str s))]
      (when-not (str/blank? t) t))))

(defn resolve-node-bin
  "Resolves Node.js binary path from explicit override, `BITECHO_NODE_BIN` env,
   or `node` on PATH."
  ([] (resolve-node-bin nil))
  ([override]
   (or (non-blank override)
       (non-blank (System/getenv "BITECHO_NODE_BIN"))
       "node")))

(defn resolve-light-node-js
  "Resolves `bitecho-light-node.cjs` path from explicit override, `BITECHO_LIGHT_NODE_JS`
   env, sibling `../bitecho/dist/bitecho-light-node.cjs`, or installed user share path."
  ([] (resolve-light-node-js nil))
  ([override]
   (or (non-blank override)
       (non-blank (System/getenv "BITECHO_LIGHT_NODE_JS"))
       (let [sibling "../bitecho/dist/bitecho-light-node.cjs"
             installed (str (System/getProperty "user.home") "/.local/share/bitecho/bitecho-light-node.cjs")]
         (if (.isFile (io/file sibling))
           sibling
           (if (.isFile (io/file installed))
             installed
             sibling))))))

(defn sha256-bytes
  "Returns lowercase 64-hex SHA-256 digest of byte array `bs`."
  [^bytes bs]
  (let [md (MessageDigest/getInstance "SHA-256")
        dig (.digest md bs)
        sb (StringBuilder. (* 2 (alength dig)))]
    (dotimes [i (alength dig)]
      (.append sb (format "%02x" (bit-and (int (aget dig i)) 0xFF))))
    (.toString sb)))

(defn sha256-utf8
  "Returns lowercase 64-hex SHA-256 digest of UTF-8 string `s`."
  [^String s]
  (sha256-bytes (.getBytes s StandardCharsets/UTF_8)))

(defn- hex->bytes
  ^bytes [^String hex]
  (let [n (quot (.length hex) 2)
        bs (byte-array n)]
    (dotimes [i n]
      (aset-byte bs i (unchecked-byte (Integer/parseInt (.substring hex (* 2 i) (+ (* 2 i) 2)) 16))))
    bs))

(defn default-exec-fn
  "Executes a command vector via `clojure.java.shell/sh`."
  [cmd-vec]
  (apply sh/sh (map str cmd-vec)))

(defn run-ctl-json
  "Invokes `bitecho-light-node.cjs ctl --state-dir <dir> ...` and parses JSON output."
  [{:keys [node-bin light-node-js state-dir exec-fn]} & args]
  (let [cmd (into [(resolve-node-bin node-bin)
                   (resolve-light-node-js light-node-js)
                   "ctl" "--state-dir" (str state-dir)]
                  (map str args))
        {:keys [exit out err]} ((or exec-fn default-exec-fn) cmd)]
    (if (zero? (long (or exit -1)))
      (try
        {:ok? true :data (json/read-str (str/trim (str out)) :key-fn keyword)}
        (catch Exception e
          {:ok? false :error :invalid-ctl-json :message (.getMessage e)}))
      {:ok? false :error :ctl-failed :exit exit :stderr (str/trim (str err))})))

(defn- parse-jsonl-entries
  [ep-id ^bytes bs from-seq to-seq]
  (let [text (String. bs StandardCharsets/UTF_8)
        turns (->> (str/split-lines text)
                   (remove str/blank?)
                   (mapv #(json/read-str % :key-fn keyword)))
        entries (->> turns
                     (map-indexed (fn [idx t]
                                    (let [raw-seq (:turn_seq t)]
                                      (when-not (integer? raw-seq)
                                        (throw (ex-info "Trace turn missing required integer :turn_seq"
                                                        {:error :missing-turn-seq :stream-id ep-id :index idx})))
                                      (let [s (long raw-seq)]
                                        {:seq s
                                         :cid (str ep-id ":t" s)
                                         :turn t}))))
                     (filter (fn [{:keys [seq]}]
                               (and (>= seq (long from-seq))
                                    (<= seq (long to-seq)))))
                     vec)]
    {:entries entries
     :turns turns}))

(defn- fetch-https-bytes
  "Binary-safe, timeout-bounded HTTPS fallback via `curl -sSf --max-time <sec> --output <tmp>`."
  [exec-fn url timeout-sec]
  (let [^File tmp (File/createTempFile "hive-devnet-https-" ".bin")]
    (try
      (let [r ((or exec-fn default-exec-fn)
               ["curl" "-sSf" "--max-time" (str (long timeout-sec)) "--output" (.getAbsolutePath tmp) url])]
        (when (zero? (long (or (:exit r) -1)))
          (cond
            (and (.isFile tmp) (pos? (.length tmp))) (Files/readAllBytes (.toPath tmp))
            (bytes? (:bytes r)) (:bytes r)
            (some? (:out r)) (.getBytes (str (:out r)) StandardCharsets/UTF_8)
            :else nil)))
      (finally
        (try (io/delete-file tmp true) (catch Exception _ nil))))))

(defn- ctl-artifact-get-bytes
  "Invokes `ctl artifact-get ... --out <tmp>` so multi-megabyte blobs never truncate
   on stdout pipe close; falls back to `:hex` when mock `exec-fn` returns inline hex."
  [cfg & args]
  (let [^File tmp (File/createTempFile "hive-devnet-blob-" ".bin")]
    (try
      (let [res (apply run-ctl-json cfg "artifact-get" (concat args ["--out" (.getAbsolutePath tmp)]))]
        (if-not (:ok? res)
          res
          (let [d (:data res)
                hex (or (:hex d) (:data_hex d) (:payload_hex d))
                bs (cond
                     (and (.isFile tmp) (pos? (.length tmp))) (Files/readAllBytes (.toPath tmp))
                     hex (hex->bytes hex)
                     :else nil)]
            {:ok? true :data d :bytes bs})))
      (finally
        (try (io/delete-file tmp true) (catch Exception _ nil))))))

(defn make-devnet-storage
  "Constructs a live devnet `ILogStorage` adapter (`BitechoDevnetStorage` / BIP §1.3
   `BitechoTraceStorage`) backed by `bitecho-light-node.cjs ctl`."
  [{:keys [state-dir node-bin light-node-js exec-fn allow-https-fallback? fetch-timeout-sec]
    :or {allow-https-fallback? true
         fetch-timeout-sec 30}}]
  (let [eff-state-dir (or state-dir (str (System/getProperty "user.home") "/.bitecho/light-node"))
        cfg {:state-dir eff-state-dir
             :node-bin node-bin
             :light-node-js light-node-js
             :exec-fn exec-fn}
        pointer-cache (atom {})]
    (reify storage/ILogStorage
      (get-blob-by-cid [_ cid]
        (let [expected (str/lower-case (str cid))
              ctl-res (ctl-artifact-get-bytes cfg "--cid" expected)
              raw-bytes (or (when (:ok? ctl-res) (:bytes ctl-res))
                            (when allow-https-fallback?
                              (fetch-https-bytes exec-fn
                                                 (str "https://ns1.bitecho.org/artifact/v1/blob/" expected)
                                                 fetch-timeout-sec)))]
          (if-not raw-bytes
            {:ok? false :error :not-found :cid expected}
            (let [actual (sha256-bytes raw-bytes)]
              (if (= actual expected)
                {:ok? true :cid actual :bytes raw-bytes}
                {:ok? false :error :cid-mismatch :expected expected :actual actual})))))

      (resolve-pointer [_ subnet path]
        (let [res (ctl-artifact-get-bytes cfg "--subnet" (str subnet) "--path" (str path))]
          (if-not (:ok? res)
            {:ok? false :error :pointer-not-found :subnet subnet :path path :detail res}
            (let [d (:data res)
                  ptr (:pointer d)
                  target-cid (or (:target ptr) (:cid d))
                  bs (:bytes res)]
              (if (str/blank? (str target-cid))
                {:ok? false :error :missing-pointer-target :subnet subnet :path path :detail d}
                (do
                  (when bs
                    (let [actual (sha256-bytes bs)]
                      (when (not= actual (str/lower-case (str target-cid)))
                        (throw (ex-info "Devnet pointer blob SHA-256 mismatch"
                                        {:error :cid-mismatch :expected target-cid :actual actual})))))
                  (when bs
                    (swap! pointer-cache assoc (str subnet ":" path) {:cid target-cid :bytes bs}))
                  {:ok? true
                   :target-cid target-cid
                   :seq (long (or (:seq ptr) (:seq d) 1))
                   :authority (or (:authority ptr) (:authority d))
                   :sig (:sig ptr)
                   :bytes bs}))))))

      (read-log-range [this stream-id from-seq to-seq]
        (let [idx-colon (str/index-of (str stream-id) ":")
              cached (get @pointer-cache (str stream-id))
              resolved (or cached
                           (when idx-colon
                             (let [sub (subs stream-id 0 idx-colon)
                                   path (subs stream-id (inc idx-colon))
                                   p (storage/resolve-pointer this sub path)]
                               (when (:ok? p) p))))
              bs (or (:bytes resolved)
                     (when-let [c (:target-cid resolved)]
                       (let [b (storage/get-blob-by-cid this c)]
                         (when (:ok? b) (:bytes b)))))]
          (if-not bs
            {:ok? false :error :stream-not-found :stream-id stream-id}
            (let [{:keys [entries]} (parse-jsonl-entries stream-id bs from-seq to-seq)
                  cids (mapv :cid entries)]
              {:ok? true
               :entries entries
               :from-seq (long from-seq)
               :to-seq (long to-seq)
               :complete-prefix? (<= (long from-seq) 1)
               :merkle-root (storage/compute-rfc6962-root cids)})))))))

(def make-trace-storage
  "Alias for `make-devnet-storage` matching the `BitechoTraceStorage` name in `HIVE-BIP-002` §1.3."
  make-devnet-storage)
