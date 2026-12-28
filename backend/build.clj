(ns build
  "The jar every Lambda runs: clojure -T:build uber"
  (:require [clojure.tools.build.api :as b]))

(def class-dir "target/classes")
(def jar "target/photochem.jar")

(defn uber [_]
  (b/delete {:path "target"})
  (let [basis (b/create-basis {:project "deps.edn"})]
    (b/copy-dir {:src-dirs ["src" "resources"] :target-dir class-dir})
    (b/compile-clj {:basis basis :class-dir class-dir
                    :ns-compile '[photochem.aws.handlers.health photochem.aws.handlers.crawl
                                  photochem.aws.handlers.api]
                    :compile-opts {:direct-linking true}})
    (b/uber {:class-dir class-dir :uber-file jar :basis basis}))
  (println "Built" jar))
