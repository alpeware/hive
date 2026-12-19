(ns bitecho.hive.vcs-sim
  "Pure Sans-IO Git-Free `SimShell` `RED -> GREEN` candidate patch verifier
   for `alpeware/hive` (`BIP-052` Wave 2, `S-BIP052-R4`).

   Transforms `base-tree-cid (RED) + patch -> candidate-tree-cid (GREEN)` purely
   in memory via `bitecho.vcs.patch` with `0` `/usr/bin/git` subprocesses and `0` atoms."
  (:require [bitecho.fressian :as fressian]
            [bitecho.vcs.patch :as vcs-patch]))

(defn init-vcs-sim-store
  "Builds an in-memory `:vcs/tree` and content-addressed blob map from `{path content}`
   (or `{path {:content ... :mode \"100644\"|\"100755\"}}`) with `0` git subprocesses."
  [path->spec]
  (let [{:keys [entries blobs]}
        (reduce-kv
         (fn [acc path spec]
           (let [{:keys [content mode]} (if (map? spec)
                                          spec
                                          {:content spec :mode "100644"})
                 ba (if (string? content) (fressian/utf8->bytes content) content)
                 cid (vcs-patch/blob-cid ba)]
             (-> acc
                 (assoc-in [:entries path] {:cid cid :mode (or mode "100644")})
                 (assoc-in [:blobs cid] ba))))
         {:entries (sorted-map) :blobs {}}
         (or path->spec {}))
        tree-base {:schema vcs-patch/tree-schema
                   :entries entries}
        tcid (vcs-patch/compute-tree-cid tree-base)]
    {:tree (assoc tree-base :tree-cid tcid)
     :blobs blobs
     :git-subprocesses-spawned 0}))

(defn verify-red-to-green
  "Purely verifies a Strict-TDD `RED -> GREEN` patch transition in memory:
   1. Evaluates `eval-fn` on `base-tree` + `blobs` and asserts `:pass?` is `false` (`:base-tree-not-red` otherwise).
   2. Applies `patch-spec` via `bitecho.vcs.patch/apply-patch` (`0` `/usr/bin/git` subprocesses).
   3. Evaluates `eval-fn` on `candidate-tree` + merged `blobs'` and asserts `:pass?` is `true`
      (`:candidate-tree-still-red` otherwise)."
  [{:keys [base-tree blobs patch-spec eval-fn opts]}]
  (let [red-res (eval-fn base-tree blobs)]
    (if (true? (:pass? red-res))
      {:ok? false
       :error :base-tree-not-red
       :base-tree-cid (:tree-cid base-tree)
       :red-result red-res
       :git-subprocesses-spawned 0}
      (let [applied (vcs-patch/apply-patch base-tree #(get blobs %) patch-spec (or opts {}))]
        (if-not (:ok? applied)
          (assoc applied :git-subprocesses-spawned 0)
          (let [candidate-tree (:tree applied)
                blobs' (merge blobs (:blobs applied))
                green-res (eval-fn candidate-tree blobs')]
            (if-not (true? (:pass? green-res))
              {:ok? false
               :error :candidate-tree-still-red
               :base-tree-cid (:tree-cid base-tree)
               :candidate-tree-cid (:result-tree-cid applied)
               :red-result red-res
               :green-result green-res
               :git-subprocesses-spawned 0}
              {:ok? true
               :base-tree-cid (:tree-cid base-tree)
               :candidate-tree-cid (:result-tree-cid applied)
               :candidate-tree candidate-tree
               :blobs blobs'
               :red-result red-res
               :green-result green-res
               :git-subprocesses-spawned 0})))))))
