(ns bitecho.hive.vopr-link
  "Pure virtual-time discrete-event link router extracted from `bitecho.sim.vopr`
   (`Axiom seq 1016`, Simon GO) so `alpeware/hive` builds 100% standalone from
   canonical `https://bitecho.org/git/*.git` pins with zero `../bitecho/dev` paths.

   Provides:
   - `create-initial-world`, `schedule-event`, `pop-event`
   - `slice-stream-bytes`, `reassemble-rfc4571-stream`, `route-packet`."
  (:require [bitecho.config :as config]
            [bitecho.crypto :as crypto]
            [bitecho.hub.persistence :as hub-persistence]
            [bitecho.primitive.blob :as data]
            [bitecho.shell.browser :as browser]
            [bitecho.state-machine :as sm]
            [bitecho.streamlet.core :as streamlet]
            [datachannel.buffer :as b]
            [datachannel.core :as dc]
            [datachannel.dtls :as dtls]
            [datachannel.tcp :as dtcp])
  (:import [java.util Arrays]))

(defn compare-event
  "Total canonical order on simulated events: strictly ordered by [virtual-time-ns event-seq]."
  [a b]
  (let [c (Long/compare (long (:t-ns a 0)) (long (:t-ns b 0)))]
    (if (zero? c)
      (Long/compare (long (:seq a 0)) (long (:seq b 0)))
      c)))

(defn make-event-queue
  "Creates an empty persistent sorted set for discrete-event scheduling."
  []
  (sorted-set-by compare-event))

(defn schedule-event
  "Schedules an event `evt` to execute at `(+ (:t-ns world) (max 0 delta-ns))`."
  [world delta-ns evt]
  (let [t-ns (+ (long (:t-ns world 0)) (max 0 (long delta-ns)))
        seq-num (long (:next-event-seq world 0))
        event-entry (assoc evt :t-ns t-ns :seq seq-num)]
    (-> world
        (update :next-event-seq inc)
        (update :event-queue conj event-entry))))

(defn pop-event
  "Removes and returns `[world event]` for the earliest scheduled event."
  [world]
  (if-let [evt (first (:event-queue world))]
    [(-> world
         (assoc :t-ns (:t-ns evt))
         (update :event-queue disj evt))
     evt]
    [world nil]))

(defn clone-bytes
  "Defensively clones byte array `bs`."
  ^bytes [bs]
  (when bs
    (Arrays/copyOf ^bytes bs (alength ^bytes bs))))

(defn- rand-int!
  [world bound]
  (let [rng (:rng world)
        val (crypto/next-int rng bound)]
    [world val]))

(defn- rand-double!
  [world]
  (let [rng (:rng world)
        val (crypto/next-double rng)]
    [world val]))

(defn default-link-config
  "Default physical link configuration between simulated nodes."
  []
  {:state :good
   :p-good->bad 0.02
   :p-bad->good 0.15
   :p-loss-good 0.005
   :p-loss-bad 0.70
   :min-latency-ns 2000000
   :max-latency-ns 15000000
   :mtu 1500
   :bitflip-prob 0.0
   :truncate-prob 0.0})

(defn- step-gilbert-elliott
  [world link]
  (let [st (:state link :good)
        [w1 r1] (rand-double! world)
        new-st (case st
                 :good (if (< r1 (:p-good->bad link 0.02)) :bad :good)
                 :bad  (if (< r1 (:p-bad->good link 0.15)) :good :bad))
        loss-prob (if (= :good new-st)
                    (:p-loss-good link 0.005)
                    (:p-loss-bad link 0.70))
        [w2 r2] (rand-double! w1)
        dropped? (< r2 loss-prob)]
    [w2 (assoc link :state new-st) dropped?]))

(defn- apply-bitflip
  [world ^bytes bs]
  (let [len (alength bs)]
    (if (pos? len)
      (let [[w1 idx] (rand-int! world len)
            [w2 bit] (rand-int! w1 8)
            out (clone-bytes bs)
            cur (aget out (int idx))
            flipped (bit-xor (int cur) (bit-shift-left 1 bit))]
        (aset-byte out (int idx) (unchecked-byte flipped))
        [w2 out])
      [world bs])))

(defn- apply-truncation
  [world ^bytes bs]
  (let [len (alength bs)]
    (if (> len 4)
      (let [[w1 drop-count] (rand-int! world (min 16 (dec len)))
            new-len (max 1 (- len (inc drop-count)))
            out (Arrays/copyOf bs (int new-len))]
        [w1 out])
      [world bs])))

(defn slice-stream-bytes
  "Slices byte array `bs` into adversarial 1-to-17-byte chunks across RFC 4571 streams."
  [world ^bytes bs]
  (let [len (if bs (alength bs) 0)]
    (loop [w world
           offset 0
           chunks []]
      (if (>= offset len)
        [w chunks]
        (let [[w' chunk-len] (rand-int! w 17)
              take-len (min (- len offset) (inc chunk-len))
              chunk (Arrays/copyOfRange bs (int offset) (int (+ offset take-len)))]
          (recur w' (+ offset take-len) (conj chunks chunk)))))))

(defn reassemble-rfc4571-stream
  "Reassembles RFC 4571 stream chunks into payload frames."
  [chunks]
  (loop [acc (b/alloc-bytes 0)
         rem-chunks chunks
         frames []]
    (if (empty? rem-chunks)
      frames
      (let [res (dtcp/decode-rfc4571-stream acc (first rem-chunks))]
        (recur (:remaining res) (rest rem-chunks) (into frames (:frames res)))))))

(defn route-packet
  "Adversarial Byte Link Router: applies Gilbert-Elliott loss, propagation jitter,
   MTU filtering, bit-flip/truncation fuzzing, and schedules delivery on the event queue."
  [world from to raw-bytes & [{:keys [tcp?] :or {tcp? false}}]]
  (let [pair #{from to}
        partitioned? (contains? (:partitions world #{}) pair)]
    (if partitioned?
      (-> world
          (update-in [:telemetry :dropped] (fnil inc 0))
          (update-in [:telemetry :dropped-partition] (fnil inc 0)))
      (let [link (get-in world [:links [from to]] (default-link-config))
            [w1 link' dropped?] (step-gilbert-elliott world link)
            w2 (assoc-in w1 [:links [from to]] link')]
        (if dropped?
          (-> w2
              (update-in [:telemetry :dropped] (fnil inc 0))
              (update-in [:telemetry :dropped-gilbert-elliott] (fnil inc 0)))
          (let [len (if raw-bytes (alength ^bytes raw-bytes) 0)]
            (if (> len (long (:mtu link' 1500)))
              (-> w2
                  (update-in [:telemetry :dropped] (fnil inc 0))
                  (update-in [:telemetry :dropped-mtu] (fnil inc 0)))
              (let [safe-bytes (clone-bytes raw-bytes)
                    [w3 r-bf] (rand-double! w2)
                    [w4 bytes-1] (if (and (< r-bf (:bitflip-prob link' 0.0)) (pos? len))
                                   (let [[w-bf mutated] (apply-bitflip w3 safe-bytes)]
                                     [(update-in w-bf [:telemetry :bitflips] (fnil inc 0)) mutated])
                                   [w3 safe-bytes])
                    [w5 r-tr] (rand-double! w4)
                    [w6 bytes-2] (if (and (< r-tr (:truncate-prob link' 0.0)) (pos? (alength ^bytes bytes-1)))
                                   (let [[w-tr truncated] (apply-truncation w5 bytes-1)]
                                     [(update-in w-tr [:telemetry :truncations] (fnil inc 0)) truncated])
                                   [w5 bytes-1])
                    min-lat (:min-latency-ns link' 2000000)
                    max-lat (:max-latency-ns link' 15000000)
                    delta (max 1 (- max-lat min-lat))
                    [w7 jitter] (rand-int! w6 delta)
                    delay-ns (+ min-lat jitter)]
                (schedule-event w7 delay-ns
                                {:type :deliver-packet
                                 :from from
                                 :to to
                                 :tcp? tcp?
                                 :bytes bytes-2})))))))))

(defn- create-validator-node
  [id seed & [{:keys [byzantine? treasury-pubkey keypair peers-map] :or {byzantine? false}}]]
  (let [rng (crypto/make-random seed)
        kp (or keypair (crypto/generate-keypair rng))
        pub-hex (streamlet/bytes->hex (:public kp))
        priv-bytes (:private kp)
        cfg (config/make-config {:mesh-nodes {pub-hex 10}
                                 :min-stake 10
                                 :byzantine? byzantine?})
        sm-state (assoc (sm/init-state [] pub-hex cfg)
                        :my-privkey priv-bytes
                        :treasury-pubkey (or treasury-pubkey pub-hex)
                        :peers-map (or peers-map {})
                        :rng rng)
        streamlet-st {:node-pubkey pub-hex
                      :cluster-size 4
                      :quorum-size 3
                      :keypair kp
                      :peers-map (or peers-map {})
                      :blocks {}
                      :notarized-blocks #{}
                      :finalized-blocks #{}
                      :head-hash "genesis"}
        dtls-cert (dtls/generate-simulated-cert (b/make-rng seed))
        webrtc-conn (dc/create-connection {:simulated-dtls? true
                                           :seed seed
                                           :cert-data dtls-cert
                                           :now-ms 0}
                                          false)
        initial-ledger (or (:ledger sm-state) {pub-hex {:balance 1000000000 :stake 10}})]
    {:id id
     :pubkey pub-hex
     :privkey priv-bytes
     :keypair kp
     :byzantine? byzantine?
     :treasury-pubkey (or treasury-pubkey pub-hex)
     :state (assoc sm-state :ledger initial-ledger)
     :streamlet streamlet-st
     :finalized-chain ["genesis"]
     :webrtc-conn webrtc-conn
     :inbox []
     :outbox []
     :pointers {}
     :blobs (data/init-blob-store)
     :diagnostics {:stale-drops 0 :corrupt-drops 0 :dropped-wire 0}}))

(defn- create-light-node-peer
  [id seed validator-pubkey]
  (let [rng (crypto/make-random seed)
        kp (crypto/generate-keypair rng)
        pub-hex (streamlet/bytes->hex (:public kp))
        browser-conn (browser/initial-conn-state)
        dtls-cert (dtls/generate-simulated-cert (b/make-rng seed))
        webrtc-conn (dc/create-connection {:simulated-dtls? true
                                           :seed seed
                                           :cert-data dtls-cert
                                           :now-ms 0}
                                          true)
        light-st (hub-persistence/init-light-state {:pubkey pub-hex} {:validator-target validator-pubkey})]
    {:id id
     :pubkey pub-hex
     :keypair kp
     :validator-target validator-pubkey
     :conn-state browser-conn
     :webrtc-conn webrtc-conn
     :light-state light-st
     :rng rng
     :inbox []
     :outbox []
     :diagnostics {:stale-callbacks 0 :aborts 0}}))

(defn create-initial-world
  "Initializes a full-stack simulated universe with `n` validators, light nodes, and links."
  [seed & [{:keys [num-validators num-light-nodes fault-config validator-ids]
            :or {num-validators 4 num-light-nodes 1}}]]
  (let [master-rng (crypto/make-random seed)
        val-ids (or validator-ids (mapv #(str "node" (inc %)) (range num-validators)))
        n (count val-ids)
        treasury-kp (crypto/generate-keypair master-rng)
        treasury-pub (streamlet/bytes->hex (:public treasury-kp))
        raw-kps (vec (repeatedly n #(crypto/generate-keypair master-rng)))
        sorted-kps (vec (sort-by #(streamlet/bytes->hex (:public %)) raw-kps))
        assigned-kps (into {} (map-indexed (fn [idx id] [id (nth sorted-kps (mod (inc idx) n))]) val-ids))
        peers-map (into {} (map (fn [[_ kp]] [(streamlet/bytes->hex (:public kp)) (:public kp)]) assigned-kps))
        raw-nodes (into (sorted-map)
                        (map-indexed (fn [idx id]
                                       [id (create-validator-node id
                                                                  (+ (long seed) (* 100 (inc idx)))
                                                                  {:byzantine? false
                                                                   :treasury-pubkey treasury-pub
                                                                   :keypair (get assigned-kps id)
                                                                   :peers-map peers-map})])
                                     val-ids))
        val-pubs (into {} (map (fn [[_ node]] [(:pubkey node) {:balance 1000000000 :stake 10}]) raw-nodes))
        nodes (into (sorted-map)
                    (map (fn [[id node]]
                           [id (-> node
                                   (assoc-in [:state :ledger] val-pubs)
                                   (assoc-in [:streamlet :peers-map] peers-map)
                                   (assoc-in [:state :peers-map] peers-map)
                                   (assoc-in [:state :streamlet :peers-map] peers-map))])
                         raw-nodes))
        light (into (sorted-map)
                    (map (fn [idx]
                           (let [lid (str "light" (inc idx))
                                 target (get-in nodes [(first val-ids) :pubkey])]
                             [lid (create-light-node-peer lid (+ (long seed) 5000 idx) target)]))
                         (range num-light-nodes)))
        links (into (sorted-map)
                    (for [a (concat val-ids (keys light))
                          b (concat val-ids (keys light))
                          :when (not= a b)]
                      [[a b] (merge (default-link-config) fault-config)]))]
    {:t-ns 0
     :next-event-seq 0
     :rng master-rng
     :rng-seed seed
     :treasury-keypair treasury-kp
     :treasury-pubkey treasury-pub
     :initial-custody 4000000000
     :total-valid-mints 0
     :total-epoch-rewards 0
     :epoch-burns 0
     :epoch-settlement-takes 0
     :sunset-custody-burned 0
     :event-queue (make-event-queue)
     :nodes nodes
     :light light
     :links links
     :partitions #{}
     :history []
     :telemetry {:dropped 0
                 :bitflips 0
                 :truncations 0
                 :events-executed 0
                 :diagnose-counts {}}}))
