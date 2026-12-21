(ns offline-examples
  "Run each example's unchanged -main offline. A child JVM points every client
  and session at a local model, then this runner checks the printed lines and
  the model requests."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [fixtures.local-model :as local-model]
            [github.copilot-sdk.command-example-fixture :as command-host]
            [github.copilot-sdk.config-example-fixture :as config-fixture]
            [github.copilot-sdk.interaction-example-fixture :as interaction]
            [github.copilot-sdk.lifecycle-example-fixture :as lifecycle]
            [github.copilot-sdk.native-offline-fixture :as fixture]
            [structured-output]))

(defn- reply [start & fragments]
  [(into [{:role "assistant" :content start}] (map #(hash-map :content %) fragments)) "stop"])

(def ^:private rainbow "Sunlight bends and reflects inside raindrops. The light spreads into different colors.")
(def ^:private rainbow-follow-up "Look for sunlit raindrops in front of you with the sun behind you.")

(defn- chat-model [requests]
  (case (count requests)
    1 (reply rainbow)
    2 (let [messages (:messages (peek requests))]
        (when-not (and (some #(and (= "assistant" (:role %)) (= rainbow (:content %))) messages)
                       (str/includes? (:content (peek messages)) "Name one condition from your answer"))
          (throw (ex-info "The chat follow-up lost its conversation history" {})))
        (reply rainbow-follow-up))))

(defn- independent-model [requests]
  (let [messages (:messages (peek requests))
        question (last (str/split-lines (:content (peek messages))))]
    (when (some #(= "assistant" (:role %)) messages)
      (throw (ex-info "Independent queries shared a conversation" {})))
    (reply (case question
             "What is 2+2?" "4."
             ("What is the capital of Japan?" "What is the capital of Japan? Answer in one sentence.") "Tokyo."
             "Who wrote Hamlet?" "William Shakespeare."))))

(defn- recall-model [requests]
  (let [messages (:messages (peek requests))]
    (case (count requests)
      1 (when-not (str/includes? (:content (peek messages)) "PINEAPPLE")
          (throw (ex-info "Missing original code word" {})))
      2 (when-not (and (some #(and (= "assistant" (:role %)) (= "PINEAPPLE" (:content %))) messages)
                       (not (str/includes? (:content (peek messages)) "PINEAPPLE")))
          (throw (ex-info "Resume did not restore the first turn" {}))))
    [[{:role "assistant" :content "PINEAPPLE"}] "stop"]))

(def ^:private extracted-note {"summary" "The beta opens Friday."
                               "actions" ["Kim will send invitations." "Lee will update the guide."]})

(defn- note-model [requests]
  (let [{:keys [type json_schema]} (:response_format (peek requests))]
    (when-not (and (= type "json_schema") (true? (:strict json_schema))
                   (= (:schema json_schema) structured-output/note-schema))
      (throw (ex-info "The model did not receive the note schema" {})))
    [[{:role "assistant" :content (json/write-str extracted-note)}] "stop"]))

(defn- answer-model [requests]
  (let [schema (get-in (peek requests) [:response_format :json_schema :schema])
        confidence (get-in schema [:properties :confidence])]
    (when-not (and (= (:required schema) ["answer" "confidence"])
                   (= (:type confidence) "number")
                   (not-any? #(contains? confidence %) [:minimum :maximum]))
      (throw (ex-info "Expected numeric confidence without provider-side minimum or maximum" {})))
    [[{:role "assistant" :content "{\"answer\":\"Paris\",\"confidence\":0.95}"}] "stop"]))

(defn- attachment-model [requests]
  (let [messages (json/write-str (:messages (peek requests)))]
    (when-not (and (str/includes? messages "The community garden grows lemon thyme.")
                   (not (str/includes? messages "The next workday is Saturday.")))
      (throw (ex-info "Expected only the selected line of the attachment" {}))))
  (reply "Lemon thyme."))

(defn- manifest-model [requests]
  (let [messages (:messages (peek requests))]
    (case (count requests)
      1 (do (when-not (str/includes? (:content (peek messages)) "sample-deps.edn")
              (throw (ex-info "The model did not receive the file path" {})))
            [[{:role "assistant" :tool_calls [{:index 0 :id "read-manifest" :type "function"
                                               :function {:name "read_attachment" :arguments "{}"}}]}] "tool_calls"])
      2 (do (when-not (some #(and (= "tool" (:role %)) (= "read-manifest" (:tool_call_id %))
                                  (str/includes? (:content %) "org.clojure/data.json")) messages)
              (throw (ex-info "The tool did not return the attached manifest" {})))
            [[{:role "assistant" :content "org.clojure/data.json"}] "stop"]))))

(defn- switched-model [requests]
  (when-not (= (mapv :model requests) (subvec ["probe-deployment" "second-deployment"] 0 (count requests)))
    (throw (ex-info "The runtime did not switch wire models" {})))
  (when (and (= 2 (count requests))
             (not (some #(and (= "assistant" (:role %)) (= "Maple Lantern" (:content %)))
                        (:messages (peek requests)))))
    (throw (ex-info "Switching models lost the first turn" {})))
  [[{:role "assistant" :content "Maple Lantern"}] "stop"])

(defn- reasoning-model [requests]
  (when-not (= "low" (:reasoning_effort (peek requests)))
    (throw (ex-info "The model did not receive the requested reasoning effort"
                    {:effort (:reasoning_effort (peek requests))})))
  (reply "30. The differences are 4, 6, 8, then 10."))

(defn- lookup-model
  "Each case is [argument expected-result]: call lookup_language with the
  argument, check the tool result, then repeat that result as the answer."
  [cases requests]
  (let [n (count requests)
        [language expected] (nth cases (quot (dec n) 2))
        id (str "lookup-" language)
        message (peek (:messages (peek requests)))]
    (if (odd? n)
      (do (when-not (str/includes? (str/lower-case (:content message)) (str/lower-case language))
            (throw (ex-info "The model did not receive the lookup request" {:language language})))
          [[{:role "assistant" :tool_calls [{:index 0 :id id :type "function"
                                             :function {:name "lookup_language"
                                                        :arguments (json/write-str {:language language})}}]}]
           "tool_calls"])
      (do (when-not (and (= "tool" (:role message)) (= (:tool_call_id message) id)
                         (str/includes? (:content message) expected))
            (throw (ex-info "Unexpected model-facing tool result" {:language language :content (:content message)})))
          (reply (:content message))))))

(defn- streamed
  "A recipe for an example that prints streamed text, then the final message."
  [& fragments]
  (let [text (apply str fragments)]
    {:model (fn [requests]
              (when-not (:stream (peek requests))
                (throw (ex-info "The example did not request streaming" {})))
              (apply reply fragments))
     :requests 1
     :output [text (str "Final: " text)]}))

(defn- no-model [_] (throw (ex-info "This example does not need a model" {})))

(def ^:private two-models
  {:client {:models {:on-list (fn [] [{:id "fixture/chat" :name "Fixture" :capabilities {}
                                       :supported-reasoning-efforts ["low"]}
                                      {:id "fixture/other" :name "Second" :capabilities {}}])}}
   :models [{:provider "fixture" :id "other" :model-id "gpt-4o" :wire-model "second-deployment"}]})

(def ^:private note-output
  ["Summary: The beta opens Friday." "Action: Kim will send invitations." "Action: Lee will update the guide."])

;; :output lists the lines (strings) or patterns that the example must print,
;; in order unless :unordered?. :client is merged into the client options;
;; :session and :resume are functions of the session options. :example names
;; the example when one example has several recipes.
(def ^:private recipes
  (merge
   (sorted-map
    "basic-chat" {:model chat-model :requests 2
                  :output [(str "Assistant: " rainbow) (str "Assistant: " rainbow-follow-up)]}
    "commands" {:run command-host/run}
    "elicitation-url" {:run command-host/run-url}
    "extension-events" {:model no-model :requests 0
                        :output [#"Opened session: .+" #"Extension state changed: .+"]}
    "file-attachments" {:model manifest-model :requests 2
                        :output ["Tool read_attachment: sample-deps.edn" "Assistant: org.clojure/data.json"]}
    "file-selection" {:model attachment-model :requests 1 :output ["Assistant: Lemon thyme."]}
    "lifecycle-hooks" lifecycle/recipe
    "metadata-api" {:model no-model :requests 0
                    :output [#"Runtime: .+ \| protocol: 4" "Saved sessions: 1"
                             #"Session .+ \| last modified: .+" #"Deleted session .+"]}
    "model-switch" (merge two-models {:model switched-model :requests 2
                                      :output ["Model: fixture/chat" "Assistant: Maple Lantern" "Switch: :applied"
                                               "Model: fixture/other" "Assistant: Maple Lantern"]})
    "permission-policy" {:model (partial lookup-model [["PRIVATE" "The private catalog is not available."]]) :requests 2
                         :output ["Permission: rejected lookup_language for PRIVATE"
                                  #"Assistant: .*The private catalog is not available.*"]}
    "query" {:model independent-model :requests 1 :output ["Assistant: Tokyo."]}
    "query-async" (streamed "Why do programmers prefer dark mode? " "Because light attracts bugs.")
    "query-multi" {:model independent-model :requests 3
                   :output ["Assistant: 4." "Assistant: Tokyo." "Assistant: William Shakespeare."]}
    "query-streaming" (streamed "An immutable value never changes. " "An update gives you a new value.")
    "reasoning-effort" (merge two-models {:model reasoning-model :requests 1
                                          :output ["Model: fixture/chat | reasoning effort: low"
                                                   "Assistant: 30. The differences are 4, 6, 8, then 10."]})
    "session-events" (let [{:keys [model]} (streamed "A compass needle is a small magnet. "
                                                     "It aligns with Earth's magnetic field.")]
                       {:model model :requests 1
                        :output ["Event: user.message" #"Text deltas: [1-9][0-9]*"
                                 "Final: A compass needle is a small magnet. It aligns with Earth's magnetic field."]})
    "session-filesystem" {:model no-model :requests 0
                          :output ["Journal in the store: true"
                                   "Read from a new client: Stored in the application's session filesystem."]}
    ;; Without recovery, resume must read the saved conversation as it is.
    "session-resume" {:model recall-model :requests 2 :resume #(assoc % :allow-transcript-recovery? false)
                      :output ["Assistant: PINEAPPLE" #"Resumed session: .+" "Assistant: PINEAPPLE"]}
    "structured-answer" {:model answer-model :requests 1 :output ["Answer: Paris | confidence: 0.95"]}
    "structured-output" {:model note-model :requests 1 :output note-output}
    "structured-output-primitive" {:model note-model :requests 1 :output note-output}
    "tool-integration" {:model (partial lookup-model [["Clojure" "Lisp"] ["Rust" "ownership"] ["COBOL" "No entry"]])
                        :requests 6
                        :output ["Tool lookup_language: Clojure" "Assistant: Clojure is a Lisp that runs on the JVM."
                                 "Assistant: Rust checks ownership at compile time."
                                 "Assistant: No entry in the example catalog."]})
   interaction/recipes config-fixture/recipes))

(defn- printed? [expected line]
  (if (string? expected) (= expected line) (re-matches expected line)))

(defn- missing-output
  "Return the expected lines that the example did not print."
  [lines expected unordered?]
  (if unordered?
    (remove (fn [e] (some #(printed? e %) lines)) expected)
    (loop [lines lines expected expected]
      (cond
        (empty? expected) []
        (empty? lines) expected
        (printed? (first expected) (first lines)) (recur (rest lines) (rest expected))
        :else (recur (rest lines) expected)))))

(defn- exercise! [name]
  (println "\nOffline smoke:" name)
  (let [{:keys [run model requests output stdin unordered?]} (get recipes name)]
    (if run
      (run)
      (let [result (fixture/exercise-turn! ["-m" "offline-examples" "--fixture-child" name] model {:stdin stdin})
            missing (missing-output (:output result) output unordered?)]
        (when (or (seq missing) (not= requests (count (:requests result))))
          (throw (ex-info "Unexpected offline example result"
                          {:example name :missing (mapv str missing)
                           :requests (count (:requests result)) :expected-requests requests}))))))
  (println "PASS:" name))

(defn- use-local-model
  "Replace the account in session options with the local model. Keep the
  example's own choices, such as streaming and the selected model."
  [base-url models options]
  (cond-> (-> options
              (update :inference merge {:providers [{:name "fixture" :provider-type :openai :base-url base-url}]
                                        :models (into [{:provider "fixture" :id "chat" :model-id "gpt-4o"
                                                        :wire-model "probe-deployment"}]
                                                      models)})
              (assoc-in [:github :capi :enabled?] false))
    (not (contains? options :model)) (assoc :model "fixture/chat")))

(defn- run-child! [name base-url _prompt]
  (let [{:keys [example client session resume models check]} (get recipes name)
        session (comp (or session identity) (partial use-local-model base-url models))]
    (local-model/install!
     {:client #(merge (assoc-in % [:github :use-logged-in-user?] false) client)
      :session session
      :resume (comp (or resume identity) session)})
    ((requiring-resolve (symbol (or example name) "-main")))
    (when check (check))))

(defn -main [& args]
  (try
    (cond
      (empty? args) (run! exercise! (keys recipes))
      (and (= 1 (count args)) (contains? recipes (first args))) (exercise! (first args))
      (and (= 4 (count args)) (= "--fixture-child" (first args))) (apply run-child! (rest args))
      :else (throw (ex-info "Expected an example name or no arguments" {:examples (keys recipes)})))
    (finally (shutdown-agents))))
