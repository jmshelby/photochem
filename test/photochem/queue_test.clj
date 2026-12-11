(ns ^:integration photochem.queue-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [photochem.queue :as q]
            [photochem.test-util :as tu]
            [photochem.util :as u]))

(use-fixtures :once (tu/with-test-system #{:mongo :queue}))

(deftest publish-consume-retry-dlq
  (let [qq (tu/queue)
        qname (str "test." (subs (u/uuid) 0 8))
        seen (atom [])]
    (q/publish! qq qname {:n 1})
    (q/publish! qq qname {:n 2 :fail true})
    (let [{:keys [done]} (q/consume! qq qname
                                     (fn [{:keys [n fail]}]
                                       (swap! seen conj n)
                                       (when fail (throw (ex-info "boom" {}))))
                                     {:max-messages 3 :max-attempts 2})]
      (is (= 3 (deref done 20000 :timeout))))
    (is (= [1 2 2] @seen))
    (Thread/sleep 300)
    (is (= 1 (:dead (q/status qq qname))))
    (q/purge! qq qname)))
