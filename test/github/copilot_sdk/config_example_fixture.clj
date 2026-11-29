(ns github.copilot-sdk.config-example-fixture
  "Local model transcripts for configuration, compaction and multi-agent examples."
  (:require [clojure.string :as str])
  (:import [java.util.concurrent CyclicBarrier TimeUnit]))

(defn- answer [text] [[{:role "assistant" :content text}] "stop"])

(defn- prompt [request] (:content (peek (:messages request))))

(defn- output-model [requests]
  (let [{:keys [tools messages]} (peek requests)]
    (when-not (= ["big_output"] (mapv #(get-in % [:function :name]) tools))
      (throw (ex-info "Only the demo tool should be available" {})))
    (case (count requests)
      1 [[{:role "assistant" :tool_calls [{:index 0 :id "spill" :type "function"
                                           :function {:name "big_output" :arguments "{}"}}]}] "tool_calls"]
      2 (let [[result & more] (filter #(= "tool" (:role %)) messages)
              text (:content result)
              ;; The session is still open, so its saved file still exists.
              saved (second (re-find #"Saved to: (\S+)" text))]
          (when-not (and (empty? more) (= "spill" (:tool_call_id result))
                         saved (str/includes? saved "/tool-output/")
                         (= (.repeat "0123456789\n" 10000) (slurp saved))
                         (str/includes? text "0123456789") (< (count text) 2000))
            (throw (ex-info "The model did not receive a reference to the complete saved result" {})))
          (answer "DONE")))))

(def ^:private capital-questions
  ["What is the capital of France?" "What is the capital of Japan?" "What is the capital of Brazil?"])
(def ^:private capitals ["Paris." "Tokyo." "Brasilia."])

(defn- capitals-model [requests]
  (let [i (dec (count requests))
        {:keys [tools messages] :as request} (peek requests)]
    (when-not (and (empty? tools)
                   (str/ends-with? (prompt request) (capital-questions i))
                   (= (subvec capitals 0 i) (mapv :content (filter #(= "assistant" (:role %)) messages))))
      (throw (ex-info "The capitals conversation did not retain its previous answers" {:turn (inc i)})))
    (answer (capitals i))))

(def ^:private topics
  ["functional programming benefits" "immutable data structures" "concurrent programming challenges"])
(def ^:private findings
  (mapv vector topics
        ["Pure functions are easier to test." "Immutable values can be shared." "Concurrent writes need coordination."]))
(def ^:private analysis "All three findings concern how programs manage changing state.")
(def ^:private summary "Use immutable data and keep shared writes explicit.")

(defn- research-topic [request]
  (some #(when (str/ends-with? (prompt request) (str "Research: " %)) %) topics))

(defn- agent-model [requests]
  (let [n (count requests)
        {:keys [tools messages] :as request} (peek requests)
        instructions (->> messages (filter #(= "system" (:role %))) (map :content) (str/join "\n"))
        topic (research-topic request)
        report (str/join "\n" (map #(str/join ": " %) findings))
        [role input output] (case n
                              (1 2 3) ["Report one concise finding" (str "Research: " topic) (get (into {} findings) topic)]
                              4 ["Identify patterns across the findings" (str "Analyze these findings:\n" report) analysis]
                              5 ["Write a short executive summary" (str "Summarize this analysis:\n" analysis) summary])]
    (when-not (and (empty? tools) (not-any? #(= "assistant" (:role %)) messages)
                   (= (min n 3) (count (distinct (map research-topic (take 3 requests)))))
                   (or (> n 3) (not-any? #(str/includes? (prompt request) %) (remove #{topic} topics)))
                   (or (< n 5) (not-any? #(str/includes? (prompt request) (second %)) findings))
                   (some? output) (str/includes? instructions role) (str/ends-with? (prompt request) input))
      (throw (ex-info "Wrong agent, context, or upstream stage data" {:request n})))
    (answer output)))

;; Hold each research prompt in its native hook until three distinct sessions
;; arrive: the example must start every turn before it waits for any of them.
(def ^:private research-gate (CyclicBarrier. 3))
(def ^:private research-sessions (atom #{}))

(defn- hold-research [{:keys [prompt]} {:keys [session-id]}]
  (when (str/starts-with? prompt "Research: ")
    (swap! research-sessions conj session-id)
    (.await research-gate 10 TimeUnit/SECONDS))
  nil)

(defn- check-parallel-research []
  (when-not (and (= 3 (count @research-sessions)) (not (.isBroken research-gate)))
    (throw (ex-info "Expected three overlapping research sessions" {}))))

(def recipes
  {"config-skill-output" {:model output-model :requests 2
                          :output ["Skill: garden-label | enabled: false" "Assistant: DONE"
                                   #"Saved tool output: .+ \| 110000 bytes"]}
   "infinite-sessions" {:model capitals-model :requests 3
                        :output (conj (mapv #(str "Assistant: " %) capitals) "Compactions: 0")}
   "multi-agent" {:model agent-model :requests 5
                  :session #(assoc-in % [:hooks :handlers :on-user-prompt-submitted] hold-research)
                  :check check-parallel-research
                  :output (conj (mapv (fn [[topic finding]] (str "Finding: " topic " - " finding)) findings)
                                (str "Analysis: " analysis) (str "Summary: " summary))}})
