(ns photochem.sources.registry
  "Keyword/string -> source constructor. Add a source by adding one entry here.")

(def constructors
  {"realtor" 'photochem.sources.realtor/create
   "redfin"  'photochem.sources.redfin/create
   "fixture" 'photochem.sources.realtor/create})

(defn create
  "Creates a source by name. ctx: {:config cfg :http http-client :fixture path}"
  [source-name ctx]
  (if-let [sym (get constructors source-name)]
    ((requiring-resolve sym) ctx)
    (throw (ex-info (str "Unknown source " source-name) {:known (keys constructors)}))))
