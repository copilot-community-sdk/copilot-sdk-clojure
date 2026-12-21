(ns github.copilot-sdk.native-offline-test
  (:require [clojure.core.async :as a]
            [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [copilot.sdk :as sdk]
            [copilot.sdk.helpers :as h]
            [github.copilot-sdk.native-offline-fixture :as fixture]))

(defn- client-options []
  {:mode :empty :base-directory (System/getenv "HOME") :github {:use-logged-in-user? false}})

(defn- session-options [base-url]
  {:model "fixture/chat" :tools {:available-tools []} :events {:streaming? true}
   :inference {:providers [{:name "fixture" :provider-type :openai :base-url base-url}]
               :models [{:id "chat" :provider "fixture" :model-id "gpt-4o" :wire-model "probe-deployment"}]}
   :github {:capi {:enabled? false}}})

(defn- run-turn! [base-url prompt options]
  (h/with-conversation [session {:client (client-options) :session (merge (session-options base-url) options)}]
    (let [event (sdk/send-and-wait!! session {:prompt prompt})]
      (when-not (and (map? event) (map? (:data event)))
        (throw (ex-info "Expected a Clojure event map" {:class (type event)})))
      {:type (:type event) :content (get-in event [:data :content])})))

(defn- switch-with-compaction! [base-url]
  (let [small {:provider "fixture" :id "small" :model-id "gpt-4o-mini" :wire-model "small-deployment"
               :max-prompt-tokens 1000 :max-output-tokens 128 :max-context-window-tokens 1128}
        opts (-> (session-options base-url)
                 (assoc-in [:github :interactive-user?] true)
                 (update-in [:inference :models] conj small))]
    (h/with-conversation [s {:client (client-options) :session opts}]
      (sdk/send-and-wait!! s {:prompt (apply str (repeat 1800 "test ")) :timeout-ms 20000})
      (mapv #(select-keys (sdk/await!! (sdk/switch-model! s "fixture/small" %)) [:status :model-id])
            [{} {:compaction-decision :cancel} {:compaction-decision :compact}]))))

(defn- budgeted-turns! [base-url prompt]
  (let [errors (a/chan 2)
        calls (atom [])
        tool {:description "Return a fixture value." :parameters {:type "object" :properties {}}
              :skip-permission? true :handler (fn [_ ctx] (swap! calls conj (:tool-name ctx)) "done")}
        definitions [(assoc tool :name "fixture_ordinary" :overrides-built-in-tool? true)
                     (assoc tool :name "fixture_conditional" :only-overrides-built-in-tool? true)
                     (assoc tool :name "fixture_both" :overrides-built-in-tool? true :only-overrides-built-in-tool? true)]
        opts (-> (session-options base-url)
                 (assoc :execution {:max-tool-turns 0}
                        :tools {:available-tools (mapv #(str "custom:" (:name %)) definitions)
                                :definitions definitions})
                 (assoc-in [:events :on-event] (fn [{:keys [type data]}]
                                                 (when (= type :copilot/session.error)
                                                   (a/put! errors (:error-type data))))))]
    (h/with-conversation [s {:client (client-options) :session opts}]
      (let [send-until-error (fn [m]
                               (sdk/await!! (sdk/send! s m))
                               (first (a/alts!! [errors (a/timeout 15000)])))
            zero (send-until-error "This request must not reach the model.")
            one (send-until-error {:prompt prompt :max-tool-turns 1})]
        {:zero zero :one one :calls @calls}))))

(def ^:private tool-name "fixture_lookup")
(def ^:private tickets
  [["call-fixture-17" "NW-17" "zone:17/northwest"]
   ["call-fixture-18" "SE-18" "zone:18/southeast"]
   ["call-fixture-19" "N-19" "zone:19/north"]])

(defn- permission [id ticket]
  {:kind "custom-tool" :tool-call-id id :tool-name tool-name :args {:ticketCode ticket}})

(defn- fixture-tools [handler]
  {:available-tools [(str "custom:" tool-name)]
   :definitions [{:name tool-name :description "Look up a fixture ticket."
                  :parameters {:type "object" :properties {:ticketCode {:type "string"}} :required ["ticketCode"]}
                  :handler handler}]})

(defn- replace-tool-turns! [base-url prompt]
  (let [[_ ticket result] (first tickets)
        [lookup] (:definitions (fixture-tools (fn [args _] (when (= (:ticketCode args) ticket) result))))
        opts (assoc (session-options base-url)
                    :tools {:available-tools ["custom:initial" (str "custom:" tool-name)]
                            :definitions [(assoc lookup :name "initial")]})]
    (h/with-conversation [s {:client (client-options) :session opts}]
      (let [ask #(h/query!! s prompt)
            before (ask)
            _ (sdk/await!! (sdk/set-tools! s [(assoc lookup :skip-permission? true) {:name "not_allowed"}]))
            replaced (ask)]
        (sdk/await!! (sdk/set-tools! s []))
        [before replaced (ask)]))))

(defn- tool-turn! [base-url prompt]
  (let [calls (atom [])
        permissions (atom [])
        lookup (into {} (map (fn [[_ ticket result]] [ticket result])) tickets)
        allowed (into #{} (map (fn [[id ticket]] (permission id ticket))) tickets)
        handler (fn [arguments {:keys [tool-call-id tool-name session-id cancelled?]}]
                  (swap! calls conj {:args arguments :tool-call-id tool-call-id :tool-name tool-name
                                     :session-id session-id :cancelled? (cancelled?)
                                     :worker (.getName (Thread/currentThread))})
                  {:result-type :success :skip-large-output-processing? true
                   :text-result-for-llm (get lookup (:ticketCode arguments) "unknown ticket")})
        authorize (fn [request ctx]
                    (let [scope (select-keys request [:kind :tool-call-id :tool-name :args])]
                      (swap! permissions conj (merge scope (select-keys ctx [:session-id :request-id
                                                                            :host-auto-approval-allowed?
                                                                            :can-accept-assisted-approval?
                                                                            :requires-human-approval?])))
                      (if (allowed scope)
                        {:kind :approve-once}
                        {:kind :reject})))
        event (run-turn! base-url prompt
                         {:session-id "fixture-tool-session"
                          :permissions {:on-request authorize}
                          :tools (fixture-tools handler)})]
    {:event event :calls @calls :permissions @permissions}))

(def ^:private memory-facts
  {"approved" "Fixture records use EDN." "denied" "Fixture output uses tabs."
   "failed" "Fixture examples use dots."})

(defn- memory-turn! [base-url prompt]
  (let [activity (atom [])
        store (fn [{:keys [fact session-id]} _]
                (swap! activity conj [:write fact session-id])
                (when (= fact (memory-facts "failed"))
                  (throw (ex-info "fixture-internal-write-error" {}))))
        consent (fn [{:keys [kind fact]} _]
                  (swap! activity conj [:consent kind fact])
                  {:kind (if (and (= kind "memory") (#{(memory-facts "approved") (memory-facts "failed")} fact))
                           :approve-once :reject)})]
    (run-turn! base-url prompt {:session-id "fixture-memory" :state {:memory {:enabled? true :store-memory store}}
                                :tools {:available-tools ["builtin:store_memory" "builtin:vote_memory"]}
                                :permissions {:on-request consent}})
    @activity))

(defn- request-id!! [requested turn call-id ticket]
  (let [[data port] (a/alts!! [requested turn] :priority true)]
    (when-not (= port requested)
      (throw (ex-info "Turn ended before a manual permission request" data)))
    (when-not (= (select-keys (:permission-request data) [:kind :tool-call-id :tool-name :args])
                 (permission call-id ticket))
      (throw (ex-info "Unexpected permission request" data)))
    (:request-id data)))

(defn- permission-observer [requested]
  (fn [{:keys [type data]}]
    (when (= type :copilot/permission.requested) (a/put! requested data))))

(defn- handlerless-resume-turn! [base-url prompt]
  (sdk/with-client [client (client-options)]
    (let [opts (session-options base-url)
          session-id (sdk/with-session [s client opts]
                       (sdk/send-and-wait!! s {:prompt prompt :timeout-ms 15000})
                       (sdk/session-id s))
          activity (atom [])
          observer (fn [{:keys [type data]}]
                     (case type
                       :copilot/permission.requested (swap! activity conj :prompted)
                       :copilot/tool.execution_complete (swap! activity conj [(:tool-call-id data) (get-in data [:error :code])])
                       nil))
          opts (-> opts (assoc :tools (fixture-tools (fn [_ _] (swap! activity conj :invoked) "unexpected")))
                   (assoc-in [:events :on-event] observer))]
      (sdk/with-resumed-session [s client session-id opts]
        (sdk/send-and-wait!! s {:prompt prompt :timeout-ms 15000})
        @activity))))

(defn- check-detached-waiter! [waiter session-id]
  (let [deadline (a/timeout 5000)
        [outcome port] (a/alts!! [waiter deadline] :priority true)
        cause (:error outcome)
        {:keys [type method error] :as data} (ex-data cause)]
    (when-not (= port waiter)
      (throw (ex-info "Detached waiter did not settle" {:session-id session-id})))
    ;; Rust may report an aborted turn or a closed session before local handle retirement.
    (when-not (or (and (= type :session-closed) (= (:session-id data) session-id))
                  (= type :turn-aborted)
                  (and (= method "session.sendAndWait") (= (:code error) -32603)
                       (= (:message error) "The session was closed or replaced while waiting for the response")))
      (throw (ex-info "Expected a detach failure from the original wait" {:outcome outcome} cause)))
    (when-not (= [nil waiter] (a/alts!! [waiter deadline] :priority true))
      (throw (ex-info "Detached waiter did not close after one outcome" {:session-id session-id})))))

(defn- continue-permission! [base-url prompt]
  (let [[call-id ticket result] (first tickets)
        calls (atom [])
        opts (assoc (session-options base-url) :tools
                    (fixture-tools (fn [args ctx] (swap! calls conj [(:tool-call-id ctx) args]) result)))
        [session-id request-id]
        (sdk/with-client [c (client-options)]
          (let [requested (a/promise-chan)
                [sid rid waiter]
                (sdk/with-session [s c (-> opts (assoc :permissions {:on-request (constantly {:kind :no-result})})
                                           (assoc-in [:events :on-event] (permission-observer requested)))]
                  (let [turn (sdk/start-turn! s {:prompt prompt :timeout-ms 15000})]
                    [(sdk/session-id s) (request-id!! requested turn call-id ticket) turn]))]
            (check-detached-waiter! waiter sid)
            [sid rid]))
        replayed (atom [])
        done (promise)
        observe (fn [{:keys [type data]}]
                  (case type
                    :copilot/permission.requested (swap! replayed conj :event)
                    :copilot/assistant.message (when (= (:content data) "Lookup confirmed.") (deliver done true))
                    nil))
        resumed (-> opts (assoc :continue-pending-work? true
                                :permissions {:on-request (fn [_ _] (swap! replayed conj :handler) {:kind :reject})})
                    (assoc-in [:events :on-event] observe))
        [ack history] (sdk/with-client [c (client-options)]
                        (with-open [s (sdk/resume-session!! c session-id resumed)]
                          (let [ack (sdk/respond!! s :permission {:request-id request-id :result {:kind :approve-once}})]
                            (when-not (deref done 15000 false) (throw (ex-info "Restored turn did not finish" {})))
                            [ack (sdk/await!! (sdk/history s))])))]
    {:ack ack :calls @calls :replayed @replayed
     :permission-history (mapv :type (filter #(= request-id (get-in % [:data :request-id])) history))
     :content (->> history (filter #(= :copilot/assistant.message (:type %))) last :data :content)}))

(defn- extension-notifications! []
  (sdk/with-client [first-client (client-options)]
    (sdk/with-client [second-client (assoc (client-options) :base-directory (str (System/getenv "HOME") "/second"))]
      (let [first-events (sdk/extension-host-state-events first-client)
            second-events (sdk/extension-host-state-events second-client)
            observe (fn [client events id]
                      (sdk/await!! (sdk/set-extension-host-state-notifications! client true))
                      (sdk/with-session [_ client {:session-id id :tools {:available-tools []}
                                                    :extensions {:enabled? false}}]
                        (let [[value port] (a/alts!! [events (a/timeout 10000)])]
                          (when-not (= port events) (throw (ex-info "No extension notification" {})))
                          (when-let [error (:error value)] (throw error))
                          value)))]
        (try
          (let [first-id (observe first-client first-events "11111111-1111-4111-8111-111111111111")
                second-id (observe second-client second-events "22222222-2222-4222-8222-222222222222")]
            (sdk/close!! first-client)
            {:first first-id :second second-id :survivor (:message (sdk/await!! (sdk/ping second-client "survivor")))})
          (finally (a/close! first-events) (a/close! second-events)))))))

(defn -main
  ([base-url prompt] (-main "text" base-url prompt))
  ([mode base-url prompt]
   (try
     (spit "result.edn" (pr-str (case mode
                                  "text" (run-turn! base-url prompt {})
                                  "switch" (switch-with-compaction! base-url)
                                  "budget" (budgeted-turns! base-url prompt)
                                  "tool" (tool-turn! base-url prompt)
                                  "replace-tools" (replace-tool-turns! base-url prompt)
                                  "memory" (memory-turn! base-url prompt)
                                  "extension-notifications" (extension-notifications!)
                                  "handlerless-resume" (handlerless-resume-turn! base-url prompt)
                                  "continue-permission" (continue-permission! base-url prompt))))
     (finally (shutdown-agents)))))

(deftest ^:native native-offline-turn
  (let [{:keys [event requests]} (fixture/exercise-turn!
                                  ["-m" "github.copilot-sdk.native-offline-test"]
                                  (constantly [[{:role "assistant" :content "Native "}
                                                {:content "turn complete."}] "stop"]))
        request (first requests)
        last-message (last (:messages request))]
    (is (= (count requests) 1))
    (is (= (select-keys request [:model :stream]) {:model "probe-deployment" :stream true}))
    (is (= (:role last-message) "user"))
    ;; The runtime can prepend a timestamp and context to the user message.
    (is (= (last (str/split-lines (:content last-message))) fixture/prompt))
    (is (= event {:type :copilot/assistant.message :content fixture/answer}))))

(deftest ^:native native-model-switch-waits-for-compaction-consent
  (let [{:keys [event requests]} (fixture/exercise-turn!
                                  ["-m" "github.copilot-sdk.native-offline-test" "switch"]
                                  (constantly [[{:role "assistant" :content "Summary."}] "stop"]))]
    (is (= event [{:status :confirmation-required :model-id "fixture/chat"}
                  {:status :cancelled :model-id "fixture/chat"}
                  {:status :applied :model-id "fixture/small"}]))
    (is (= (count requests) 2) "Only the initial turn and the approved compaction call the model.")))

(deftest ^:native native-extension-notifications-stay-with-their-owner
  (let [{:keys [event requests]} (fixture/exercise-turn!
                                  ["-m" "github.copilot-sdk.native-offline-test" "extension-notifications"]
                                  (fn [_] (throw (ex-info "Notifications must not call a model" {}))))]
    (is (= requests []))
    (is (= event {:first "11111111-1111-4111-8111-111111111111"
                 :second "22222222-2222-4222-8222-222222222222" :survivor "pong: survivor"}))))

(deftest ^:native native-logical-model-turn-budget
  (let [{:keys [event requests]} (fixture/exercise-turn!
                                  ["-m" "github.copilot-sdk.native-offline-test" "budget"]
                                  (fn [history]
                                    (when (> (count history) 1) (throw (ex-info "Turn exceeded its model budget" {})))
                                    [[{:role "assistant" :tool_calls [{:index 0 :id "call-one" :type "function"
                                                                       :function {:name "fixture_ordinary" :arguments "{}"}}]}]
                                     "tool_calls"]))]
    (is (= event {:zero "max_tool_turns" :one "max_tool_turns" :calls ["fixture_ordinary"]}))
    (is (= (count requests) 1))
    (is (= (mapv #(get-in % [:function :name]) (:tools (first requests))) ["fixture_ordinary"]))
    (is (= (last (str/split-lines (:content (last (:messages (first requests)))))) fixture/prompt))))

(defn- tool-model [calls history]
  (let [request (peek history)]
    (case (count history)
      1 [[{:role "assistant"
           :tool_calls (mapv (fn [i [id ticket]]
                               {:index i :id id :type "function"
                                :function {:name tool-name :arguments (json/write-str {:ticketCode ticket})}})
                             (range) calls)}]
         "tool_calls"]
      2 (let [tool-messages (filter #(= (:role %) "tool") (:messages request))]
          (when-not (= (frequencies (map (juxt :tool_call_id :content) tool-messages))
                       (frequencies (map (fn [[id _ result]] [id result]) calls)))
            (throw (ex-info "Unexpected model-facing tool result" {:tool-messages tool-messages})))
          [[{:role "assistant" :content "Lookup confirmed."}] "stop"])
      (throw (ex-info "Unexpected model request" {:count (count history)})))))

(deftest ^:native native-offline-custom-tool-turn
  (let [{{:keys [event calls permissions]} :event requests :requests}
        (fixture/exercise-turn! ["-m" "github.copilot-sdk.native-offline-test" "tool"] (partial tool-model tickets))]
    (is (= (mapv #(get-in % [:function :name]) (:tools (first requests))) [tool-name]))
    (is (= (count requests) 2))
    (let [ids (map :request-id permissions)]
      (is (every? #(and (string? %) (not (str/blank? %))) ids))
      (is (= (count (set ids)) (count tickets))))
    (is (= (frequencies (map #(dissoc % :request-id) permissions))
           (frequencies (map (fn [[id ticket]] (assoc (permission id ticket) :session-id "fixture-tool-session"
                                                     :host-auto-approval-allowed? true :can-accept-assisted-approval? false
                                                     :requires-human-approval? false))
                             tickets))))
    (is (= (frequencies calls)
           (frequencies (map (fn [[id ticket]] {:args {:ticketCode ticket} :tool-call-id id :tool-name tool-name
                                                :session-id "fixture-tool-session" :cancelled? false
                                                :worker "copilot-native-request"})
                             tickets))))
    (is (= event {:type :copilot/assistant.message :content "Lookup confirmed."}))))

(deftest ^:native native-offline-live-tool-replacement
  (let [{:keys [event requests]}
        (fixture/exercise-turn! ["-m" "github.copilot-sdk.native-offline-test" "replace-tools"]
                                (fn [history]
                                  (case (count history)
                                    1 [[{:role "assistant" :content "Initial."}] "stop"]
                                    4 [[{:role "assistant" :content "Removed."}] "stop"]
                                    (tool-model (take 1 tickets) (subvec history 1)))))]
    (is (= event ["Initial." "Lookup confirmed." "Removed."]))
    (is (= (mapv (fn [request] (mapv #(get-in % [:function :name]) (:tools request))) requests)
           [["initial"] [tool-name] [tool-name] []]))))

(deftest ^:native native-memory-writes-require-runtime-validation-and-consent
  (let [requests-tool
        (fn [history]
          (if-let [id (get ["approved" "invalid" "failed" "denied"] (dec (count history)))]
            [[{:role "assistant"
               :tool_calls [{:index 0 :id id :type "function"
                             :function {:name "store_memory"
                                        :arguments (json/write-str
                                                    (cond-> {:subject "fixture format" :citations "fixture.edn:1"
                                                             :reason "It selects the fixture reader."}
                                                      (memory-facts id) (assoc :fact (memory-facts id))))}}]}]
             "tool_calls"]
            [[{:role "assistant" :content "Finished."}] "stop"]))
        {:keys [event requests]} (fixture/exercise-turn! ["-m" "github.copilot-sdk.native-offline-test" "memory"] requests-tool)
        results (into {} (comp (filter #(= "tool" (:role %))) (map (juxt :tool_call_id :content)))
                      (:messages (last requests)))]
    (is (= (mapv #(get-in % [:function :name]) (:tools (first requests))) ["store_memory"]))
    (is (= event [[:consent "memory" (memory-facts "approved")] [:write (memory-facts "approved") "fixture-memory"]
                  [:consent "memory" (memory-facts "failed")] [:write (memory-facts "failed") "fixture-memory"]
                  [:consent "memory" (memory-facts "denied")]]))
    (is (str/includes? (get results "invalid" "") "fact: Required"))
    (is (= (select-keys results ["approved" "failed"])
           {"approved" "Memory stored successfully."
            "failed" "Unable to store memory because the memory store reported an error."}))))

(deftest ^:native native-offline-handlerless-resume-permission
  (let [{:keys [event requests]} (fixture/exercise-turn!
                                  ["-m" "github.copilot-sdk.native-offline-test" "handlerless-resume"]
                                  (fn [history]
                                    (case (count history)
                                      1 [[{:role "assistant" :content "Ready to resume."}] "stop"]
                                      2 (tool-model (take 1 tickets) (subvec history 1))
                                      3 [[{:role "assistant" :content "Denied."}] "stop"])))]
    (is (= (count requests) 3))
    (is (= event [[(ffirst tickets) "denied"]]))))

(deftest ^:native native-offline-continue-pending-permission
  (let [{:keys [event]} (fixture/exercise-turn!
                         ["-m" "github.copilot-sdk.native-offline-test" "continue-permission"]
                         (partial tool-model (take 1 tickets)))
        [call-id ticket] (first tickets)]
    (is (= event {:ack {:success true}
                  :calls [[call-id {:ticketCode ticket}]] :replayed []
                  :permission-history [:copilot/permission.requested :copilot/permission.completed]
                  :content "Lookup confirmed."}))))
