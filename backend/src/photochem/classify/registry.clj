(ns photochem.classify.registry
  "Backend keyword -> constructor (fn [classifier-id instance-config] -> Classifier).
   Adding a backend = one namespace + one entry here.")

(def backends
  {:source-tags       'photochem.classify.backends.source-tags/create
   :stub              'photochem.classify.backends.stub/create
   :ollama            'photochem.classify.backends.ollama/create
   :openai-compatible 'photochem.classify.backends.openai-compat/create
   :http              'photochem.classify.backends.http/create})

(defn create [id {:keys [backend] :as instance-cfg}]
  (if-let [sym (get backends backend)]
    ((requiring-resolve sym) id instance-cfg)
    (throw (ex-info (str "Unknown classifier backend " backend " for " id) {:known (keys backends)}))))

(defn create-all [classify-cfg]
  (into {} (for [[id icfg] (:classifiers classify-cfg)] [id (delay (create id icfg))])))
