(ns ^:integration photochem.health-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [hato.client :as hc]
            [photochem.health :as health]
            [photochem.main :as main]
            [photochem.test-util :as tu]
            [photochem.util :as u]))

(use-fixtures :once tu/with-store)

(deftest health-answers-over-http
  (let [server (main/start-server tu/*sys* {:host "127.0.0.1" :port 18080})]
    (try
      (let [r (hc/get "http://127.0.0.1:18080/health")]
        (is (= 200 (:status r)))
        (is (= {:ok true :stage "local"} (u/<-json (:body r)))))
      (finally (main/stop-server server)))))

(deftest health-fails-when-the-table-is-missing
  (is (= {:ok false :stage "local"}
         (health/check (assoc-in tu/*sys* [:store :table] "photochem-no-such-table")))))
