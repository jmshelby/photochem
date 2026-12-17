(ns ^:integration photochem.health-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [hato.client :as hc]
            [photochem.aws.handlers.health :as handler]
            [photochem.health :as health]
            [photochem.main :as main]
            [photochem.test-util :as tu]
            [photochem.util :as u])
  (:import (java.io ByteArrayOutputStream)))

(use-fixtures :once tu/with-store)

(deftest health-answers-over-http
  (let [server (main/start-server tu/*sys* {:host "127.0.0.1" :port 18080})]
    (try
      (let [r (hc/get "http://127.0.0.1:18080/health")]
        (is (= 200 (:status r)))
        (is (= {:ok true :stage "local"} (u/<-json (:body r)))))
      (finally (main/stop-server server)))))

(deftest the-lambda-writes-its-answer-as-json
  (let [out (ByteArrayOutputStream.)]
    (handler/answer tu/*sys* out)
    (is (= {:ok true :stage "local"} (u/<-json (str out))))))

(deftest health-fails-when-the-table-is-missing
  (is (= {:ok false :stage "local"}
         (health/check (assoc-in tu/*sys* [:store :table] "photochem-no-such-table")))))
