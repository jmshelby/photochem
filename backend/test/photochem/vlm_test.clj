(ns photochem.vlm-test
  (:require [clojure.test :refer [deftest is]]
            [photochem.classify.vlm :as vlm]))

(deftest parses-model-output
  (is (= {:category "bedroom" :subtype "primary" :exterior false :has_text false :confidence 0.9}
         (dissoc (vlm/parse-result "{\"category\":\"bedroom\",\"subtype\":\"primary\",\"shows_house_exterior\":false,\"has_readable_text\":false,\"confidence\":0.9}") :raw)))
  (is (= "living_room" (:category (vlm/parse-result "```json\n{\"category\": \"Living Room\", \"confidence\": 85}\n```"))))
  (is (= 0.85 (:confidence (vlm/parse-result "{\"category\": \"kitchen\", \"confidence\": 85}"))))
  (is (= "none" (:subtype (vlm/parse-result "{\"category\": \"kitchen\", \"subtype\": \"primary\"}")))
      "subtype only kept where it matters"))

(deftest rejects-garbage
  (is (thrown? clojure.lang.ExceptionInfo (vlm/parse-result "I think it's a kitchen")))
  (is (thrown? clojure.lang.ExceptionInfo (vlm/parse-result "{\"category\": \"the room or view shown\"}"))))

(deftest prompt-renders
  (let [p (vlm/render-prompt "prompts/room-v1.txt" {:position 2 :photo-count 30})]
    (is (re-find #"kitchen, bathroom" p))
    (is (re-find #"photo 3 of 30" p))))
