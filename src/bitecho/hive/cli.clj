(ns bitecho.hive.cli
  "Pure Sans-IO declarative CLI specification, help renderer, and strict argument
   parser shared across Bitecho Hive entrypoints (AGENTS.md Rule 6, BIP-037 Wave 7)."
  (:require [clojure.string :as str]))

(defn flag-inventory
  "Returns the ordered vector of CLI flag strings declared in `spec`."
  [spec]
  (mapv :flag (:flags spec)))

(defn render-help
  "Renders deterministic CLI help text documenting every flag declared in `spec`."
  [{:keys [title usage flags]}]
  (let [rows (mapv (fn [{:keys [flag arg doc]}]
                     [(if (and arg (not (str/blank? arg)))
                        (str flag " " arg)
                        flag)
                      (str (or doc ""))])
                   flags)
        col-width (long (max 28 (+ 2 (reduce max 0 (map (comp count first) rows)))))]
    (str title "\n"
         "Usage: " usage "\n\n"
         "Options:\n"
         (apply str
                (map (fn [[left doc]]
                       (let [pad (max 2 (- col-width (count left)))]
                         (str "  " left (apply str (repeat pad \space)) doc "\n")))
                     rows)))))

(defn- apply-value-flag
  [opts flag-name {:keys [kind key values parse-fn default-val]} v]
  (case kind
    :str (assoc opts key (str v))
    :raw-str (assoc opts key v)
    :conj-str (update opts key (fnil conj []) (str v))
    :long (assoc opts key (Long/parseLong (str v)))
    :opt-long-or-default (assoc opts key (or (parse-long (str v)) default-val))
    :double (assoc opts key (Double/parseDouble (str v)))
    :keyword (assoc opts key (keyword (str v)))
    :lower-keyword (assoc opts key (keyword (str/lower-case (str v))))
    :enum (let [lv (str/lower-case (str v))]
            (if (contains? values lv)
              (assoc opts key (get values lv))
              (throw (ex-info (str "Invalid " flag-name ": " v) {:value v}))))
    :parse-fn (assoc opts key (parse-fn v))
    (throw (ex-info (str "Unsupported CLI flag kind: " kind) {:flag flag-name :kind kind}))))

(defn parse-args
  "Parses `args` against declarative `spec` (`{:defaults ... :flags ... :unknown-mode :throw|:ignore}`).
   Unknown flags throw loudly unless `:unknown-mode :ignore` is set."
  [{:keys [defaults flags unknown-mode] :or {unknown-mode :throw}} args]
  (let [by-flag (into {} (map (juxt :flag identity)) flags)
        inv (mapv :flag flags)]
    (loop [opts (or defaults {})
           rem-args (seq args)]
      (if-not rem-args
        opts
        (let [k (first rem-args)]
          (if-let [fs (get by-flag k)]
            (if (= :flag (:kind fs))
              (recur (assoc opts (:key fs) (if (contains? fs :value) (:value fs) true))
                     (next rem-args))
              (if (and (not= :ignore unknown-mode) (nil? (next rem-args)))
                (throw (ex-info (str "Missing value for flag: " k) {:flag k :inventory inv}))
                (let [v (second rem-args)]
                  (recur (apply-value-flag opts k fs v)
                         (nnext rem-args)))))
            (if (= :ignore unknown-mode)
              (recur opts (next rem-args))
              (throw (ex-info (str "Unknown flag: " k) {:flag k :inventory inv})))))))))
