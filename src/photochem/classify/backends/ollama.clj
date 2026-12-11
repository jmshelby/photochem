(ns photochem.classify.backends.ollama
  "Any Ollama vision model. Config: {:url :model :prompt :image-width :timeout-ms :options}"
  (:require [hato.client :as hc]
            [photochem.classify.protocol :as p]
            [photochem.classify.vlm :as vlm]
            [photochem.util :as u]))

(defrecord Ollama [id url model prompt image-width timeout-ms options]
  p/Classifier
  (classify [_ _photo image-bytes ctx]
    (let [img (vlm/image-b64 image-bytes image-width)
          body {:model model :stream false :think false :keep_alive "30m"
                :format vlm/schema
                :options (merge {:temperature 0 :num_predict 200} options)
                :messages [{:role "user" :content (vlm/render-prompt prompt ctx) :images [img]}]}]
      (vlm/with-retry 2
        (fn []
          (let [resp (hc/post (str url "/api/chat")
                              {:body (u/->json body) :content-type :json :as :string
                               :timeout (or timeout-ms 120000) :throw-exceptions? false})]
            (when-not (= 200 (:status resp))
              (throw (ex-info (str "Ollama HTTP " (:status resp)) {:body (:body resp)})))
            (vlm/parse-result (get-in (u/<-json (:body resp)) [:message :content]))))))))

(defn create [id {:keys [url model prompt image-width timeout-ms options]}]
  (->Ollama id url model (or prompt "prompts/room-v1.txt") image-width timeout-ms options))
