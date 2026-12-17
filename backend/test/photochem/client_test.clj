(ns photochem.client-test
  (:require [clojure.test :refer [deftest is]]
            [photochem.store.client :as client]))

(deftest emulator-must-be-on-this-machine
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"loopback"
                        (client/connect {:table "t" :region "us-east-1"
                                         :emulator {:endpoint "https://dynamodb.us-east-1.amazonaws.com" :dir "x"}}))))

(deftest missing-emulator-says-how-to-start-it
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"docker compose up --build --wait"
                        (client/connect {:table "t" :region "us-east-1"
                                         :emulator {:endpoint "https://127.0.0.1:9297" :dir "/nonexistent"}}))))
