(ns github.copilot-sdk.interaction-example-fixture
  "Local model conversations for the interaction and pending-tool examples."
  (:require [clojure.data.json :as json]))

(defn- call [name arguments]
  [[{:role "assistant"
     :tool_calls [{:index 0 :id "demo-call" :type "function"
                   :function {:name name :arguments (json/write-str arguments)}}]}]
   "tool_calls"])

(defn- answer [messages expected response]
  (when-not (= (mapv (juxt :tool_call_id :content) (filter #(= (:role %) "tool") messages))
               [["demo-call" expected]])
    (throw (ex-info "The model did not receive the expected tool result"
                    {:expected expected :received (mapv :content (filter #(= (:role %) "tool") messages))})))
  [[{:role "assistant" :content response}] "stop"])

(defn- input-model [cases requests]
  (let [{:keys [tools messages]} (peek requests)]
    (when-not (= (mapv #(get-in % [:function :name]) tools) ["ask_user"])
      (throw (ex-info "Only ask_user should be available" {})))
    (let [[args expected reply] (nth cases (quot (dec (count requests)) 2))]
      (if (odd? (count requests)) (call "ask_user" args) (answer messages expected reply)))))

(def ^:private color {:question "Which color?" :choices ["Blue" "Green"]})
(def ^:private blue [color "User selected: Blue" "The chosen color is Blue."])
(def ^:private skipped [color "User responded: The user was unable to respond due to an error"
                        "No answer was available."])
(def ^:private style [{:question "Concise or verbose?" :choices ["concise" "verbose"]}
                      "User selected: concise" "Hello!"])

(defn- parcel-model [requests]
  (let [{:keys [tools messages]} (peek requests)]
    (when-not (= (mapv #(get-in % [:function :name]) tools) ["parcel_status"])
      (throw (ex-info "Only parcel_status should be available" {})))
    (case (count requests)
      1 (call "parcel_status" {:parcel "NW-17"})
      2 (answer messages "in transit" "Parcel NW-17 is in transit."))))

(defn- no-model [_] (throw (ex-info "The application form needs no model" {})))

(def recipes
  {"user-input" {:model (partial input-model [blue skipped]) :requests 4
                 :output ["Question: Which color? | answer: Blue" "Assistant: The chosen color is Blue."
                          "Question: Which color? | skipped" "Assistant: No answer was available."]}
   "user-input-simple" {:model (partial input-model [style]) :requests 2
                        :output ["Question: Concise or verbose? | answer: concise" "Assistant: Hello!"]}
   "ask-user-failure" {:model (partial input-model [skipped]) :requests 2
                       :output ["Question: Which color? | skipped" "Assistant: No answer was available."]}
   "user-input-stdin" {:stdin "Green\n" :requests 2
                       :model (partial input-model [[color "User selected: Green" "Green."]])
                       :output ["Question: Which color?" "Assistant: Green."]}
   "user-input-stdin-freeform" {:example "user-input-stdin" :stdin "Coral\n" :requests 2
                                :model (partial input-model [[color "User responded: Coral" "Coral."]])
                                :output ["Assistant: Coral."]}
   "user-input-stdin-eof" {:example "user-input-stdin" :stdin "" :requests 2
                           :model (partial input-model [skipped])
                           :output [(str "Assistant: " (last skipped))]}
   "elicitation-provider" {:model no-model :requests 0 :output ["Form: accept | color: Blue"]}
   "manual-tool-resume" {:model parcel-model :requests 2
                         :output ["Client 1: closing with the permission request pending."
                                  "Client 2: approved; closing with the tool call pending."
                                  "Client 3: answered the tool call."
                                  "Assistant: Parcel NW-17 is in transit."]}})
