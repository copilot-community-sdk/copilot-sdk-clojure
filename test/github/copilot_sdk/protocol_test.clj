(ns github.copilot-sdk.protocol-test
  (:require [clojure.core.async :as async :refer [>!! <!!]]
            [clojure.core.async.impl.protocols :as async-protocols]
            [clojure.data.json :as json]
            [clojure.test :refer [deftest is testing]]
            [github.copilot-sdk.framed-peer :as peer]
            [github.copilot-sdk.protocol :as protocol])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream
            InputStream IOException PipedInputStream PipedOutputStream]
           [java.nio ByteBuffer]
           [java.nio.channels Channels Pipe]
           [java.nio.charset StandardCharsets]))

(defn- wait-for
  [pred timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (cond
        (pred) true
        (< (System/currentTimeMillis) deadline) (do (Thread/sleep 5) (recur))
        :else false))))

(defn- controlled-exploding-input-stream
  [entered release-read failure]
  (let [read! (fn []
                (deliver entered true)
                @release-read
                (throw failure))]
    (proxy [InputStream] []
      (read
        ([] (read!))
        ([_buffer] (read!))
        ([_buffer _offset _length] (read!)))
      (close []
        (deliver release-read true)))))

(defn- write-framed-json!
  [out value]
  (let [body (.getBytes (json/write-str value) StandardCharsets/UTF_8)
        header (.getBytes (str "Content-Length: " (alength body) "\r\n\r\n")
                          StandardCharsets/UTF_8)]
    (.write out header)
    (.write out body)
    (.flush out)))

(deftest generated-opaque-event-paths-preserve-source-key-spelling
  (let [arguments {:snake_key {:mixedCase true}}
        event {:id "event-1"
               :timestamp "2026-08-13T08:00:00Z"
               :type "assistant.message"
               :data {:content "done"
                      :toolRequests
                      [{:toolCallId "tool-1"
                        :name "example"
                        :arguments arguments}]}}
        live (#'protocol/normalize-incoming
              {:method "session.event" :params {:event event}})
        historical (#'protocol/normalize-incoming
                    {:id "response-1" :result {:events [event]}})
        completed (#'protocol/normalize-response
                   "session.sendAndWait"
                   {:id "response-2" :result {:response event :completionEventId "fence"}})]
    (is (= arguments
           (get-in live
                   [:params :event :data :tool-requests 0 :arguments])))
    (is (= arguments
           (get-in historical
                   [:result :events 0 :data :tool-requests 0 :arguments])))
    (is (= (:result completed)
           {:response (get-in live [:params :event]) :completion-event-id "fence"}))))

(deftest response-format-json-is-opaque-in-live-and-historical-events
  (doseq [event-type ["user.message" "system.notification"]
          formats [{} {:format nil} {:initialFormat false}
                   {:format {:jsonSchema {:properties {:Mixed_Case {:type "string"}}
                                          :required ["Mixed_Case"]}}
                    :initialFormat [{:Vendor/keep_Name [nil false 42]}]}]]
    (let [event {:type event-type :data {:responsesTextFormat formats}}
          live (get-in (#'protocol/normalize-incoming {:method "session.event" :params {:event event}})
                       [:params :event])
          historical (get-in (#'protocol/normalize-incoming {:id 1 :result {:events [event]}})
                             [:result :events 0])
          expected (cond-> formats
                     (contains? formats :initialFormat)
                     (-> (dissoc :initialFormat) (assoc :initial-format (:initialFormat formats))))]
      (is (= (:data live) {:responses-text-format expected}))
      (is (= historical live)))))

(deftest escalation-scores-keep-distinct-model-keys-in-live-and-historical-events
  (let [scores {:Model_ID 0.1 :model-id 0.9}
        event {:type "session.escalated" :data {:fromModel "a" :target {:modelId "b"} :hydraScores scores}}
        live (#'protocol/normalize-incoming {:method "session.event" :params {:event event}})
        history (#'protocol/normalize-incoming {:id 1 :result {:events [event]}})]
    (is (= (get-in live [:params :event :data]) (get-in history [:result :events 0 :data])
           {:from-model "a" :target {:model-id "b"} :hydra-scores scores}))))

(deftest test-read-loop-stops-on-eof
  (testing "EOF stops read loop and fails pending requests"
    (let [state-atom (atom {:connection (protocol/initial-connection-state)})
          pending-ch (async/chan 1)
          _ (swap! state-atom assoc-in [:connection :pending-requests 1] {:ch pending-ch})
          in (ByteArrayInputStream. (byte-array 0))
          out (ByteArrayOutputStream.)
          conn (protocol/connect in out state-atom)]
      (try
        (is (true? (wait-for #(false? (get-in @state-atom [:connection :running?])) 200)))
        (let [result (<!! pending-ch)]
          (is (some? result))
          (is (= -32000 (get-in result [:error :code]))))
        (finally
          (protocol/disconnect conn))))))

(deftest eof-drains-parsed-notifications-before-closing-the-channel
  (let [frames (ByteArrayOutputStream.)
        count-notifications 1500
        response-ch (async/chan 1)
        unanswered-ch (async/chan 1)
        state (atom {:connection
                     (assoc (protocol/initial-connection-state)
                            :pending-requests
                            {"answered" {:ch response-ch}
                             "unanswered" {:ch unanswered-ch}})})]
    (dotimes [index count-notifications]
      (write-framed-json! frames {:jsonrpc "2.0" :method "progress"
                                  :params {:index index}}))
    (write-framed-json! frames {:jsonrpc "2.0" :id "answered"
                                :result {:messageId "last-response"}})
    (let [conn (protocol/connect (ByteArrayInputStream. (.toByteArray frames))
                                 (ByteArrayOutputStream.) state)]
      (try
        (.join ^Thread (:read-thread conn) 5000)
        (is (not (.isAlive ^Thread (:read-thread conn))))
        (is (= (first (async/alts!! [response-ch (async/timeout 5000)]))
               {:result {:message-id "last-response"}}))
        (is (= (get-in (first (async/alts!! [unanswered-ch (async/timeout 5000)]))
                       [:error :code])
               -32000))
        (let [collected (async/into [] (protocol/notifications conn))
              [notifications port] (async/alts!! [collected (async/timeout 5000)])]
          (is (= port collected))
          (is (= (count notifications) count-notifications))
          (is (every? true? (map-indexed #(= (get-in %2 [:params :index]) %1)
                                         notifications))))
        (finally
          (protocol/disconnect conn))))))

(deftest disconnect-cancels-a-backpressured-eof-drain
  (let [frames (ByteArrayOutputStream.)
        state (atom {:connection (protocol/initial-connection-state)})]
    (dotimes [index 1500]
      (write-framed-json! frames {:jsonrpc "2.0" :method "progress"
                                  :params {:index index}}))
    (let [conn (protocol/connect (ByteArrayInputStream. (.toByteArray frames))
                                 (ByteArrayOutputStream.) state)
          ^Thread dispatcher (get-in @state [:connection :notification-thread])]
      (try
        (.join ^Thread (:read-thread conn) 5000)
        (is (not (.isAlive ^Thread (:read-thread conn))))
        (is (= (protocol/disconnect conn) []))
        (is (not (.isAlive dispatcher)))
        (is (async-protocols/closed? (protocol/notifications conn)))
        (is (.isEmpty ^java.util.concurrent.LinkedBlockingQueue (:notification-queue conn)))
        (is (nil? (async/poll! (protocol/notifications conn))))
        (finally
          (protocol/disconnect conn))))))

(deftest notification-overflow-fails-at-the-first-missing-frame
  (let [frames (ByteArrayOutputStream.)
        pending (async/chan 1)
        state (atom {:connection (assoc (protocol/initial-connection-state)
                                        :pending-requests {"pending" {:ch pending}})
                     :options {:notification-queue-size 1}})]
    (dotimes [index 1100]
      (write-framed-json! frames {:method "session.event" :params {:index index}}))
    (write-framed-json! frames {:id "pending" :result "after loss"})
    (let [conn (protocol/connect (ByteArrayInputStream. (.toByteArray frames))
                                 (ByteArrayOutputStream.) state)]
      (try
        (.join ^Thread (:read-thread conn) 5000)
        (let [[response] (async/alts!! [pending (async/timeout 1000)])
              [events] (async/alts!! [(async/into [] (protocol/notifications conn))
                                      (async/timeout 5000)])]
          (is (= (get-in response [:error :data :code]) "notification_queue_full"))
          (is (= (get-in @state [:connection :terminal-error]) (:error response)))
          (is (< 0 (count events) 1100))
          (is (every? true? (map-indexed #(= (get-in %2 [:params :index]) %1) events))))
        (finally
          (protocol/disconnect conn))))))

(deftest host-failure-rejects-pending-rpc-with-its-original-error
  (let [pipe (Pipe/open)
        state (atom {:connection (protocol/initial-connection-state)})
        conn (protocol/connect (Channels/newInputStream (.source pipe)) (ByteArrayOutputStream.) state)
        pending (protocol/send-request conn "ping" {})
        error {:code -32000 :message "Callback queue full" :data {:code "callback_queue_full"}}]
    (try
      (protocol/end-input! conn error)
      (protocol/end-input! conn)
      (is (= (first (async/alts!! [pending (async/timeout 1000)])) {:error error}))
      (is (= (get-in @state [:connection :terminal-error]) error))
      (finally
        (protocol/disconnect conn)
        (.close (.sink pipe))))))

(deftest notification-admission-precedes-later-frames-and-fails-closed
  (let [registration (atom :original)
        admit (fn [{:keys [params] :as msg}]
                (if (= "s" (:session-id params))
                  (assoc msg ::registration @registration)
                  (throw (ex-info "private detail" {}))))
        {:keys [conn ->client <-client]} (peer/open-connection {:prepare-notification admit})]
    (try
      (let [first-rpc (protocol/send-request conn "replace" {}
                                             {:on-response-inline (fn [_] (reset! registration :replacement))})
            pending (protocol/send-request conn "pending" {})
            {:keys [id]} (peer/read-framed <-client)]
        (peer/write-framed! ->client {:method "message" :params {:sessionId "s"}})
        (peer/write-framed! ->client {:id id :result {}})
        (peer/write-framed! ->client {:method "message" :params {:sessionId "s"}})
        (peer/write-framed! ->client {:method "message" :params {}})
        (is (= (first (async/alts!! [first-rpc (async/timeout 1000)])) {:result {}}))
        (is (= (first (async/alts!! [pending (async/timeout 1000)]))
               {:error {:code -32000 :message "Notification admission failed"
                        :data {:code "notification_admission_failed"}}}))
        (let [[messages] (async/alts!! [(async/into [] (protocol/notifications conn)) (async/timeout 2000)])]
          (is (= (mapv ::registration messages) [:original :replacement]))))
      (finally
        (protocol/disconnect conn)
        (.close ->client)
        (.close <-client)))))

(deftest failed-write-rejects-pending-and-subsequent-requests
  (let [pipe (Pipe/open)
        writing (promise)
        release (promise)
        out (proxy [ByteArrayOutputStream] []
              (flush []
                (deliver writing true)
                @release
                (throw (IOException. "native write refused"))))
        state (atom {:connection (protocol/initial-connection-state)})
        conn (protocol/connect (Channels/newInputStream (.source pipe)) out state)]
    (try
      (let [first-rpc (protocol/send-request conn "first" {})
            _ (is (= (deref writing 1000 false) true))
            next-rpc (protocol/send-request conn "next" {})]
        (deliver release true)
        (let [[response] (async/alts!! [first-rpc (async/timeout 1000)])
              [queued] (async/alts!! [next-rpc (async/timeout 1000)])]
          (is (= (get-in response [:error :data :code]) "write_failed"))
          (is (re-find #"native write refused" (get-in response [:error :message] "")))
          (is (= queued response))
          (is (nil? (async/poll! (:outgoing-ch conn))) "A failed writer must not retain the unsent request")
          (is (= (second (async/alts!! [(protocol/notifications conn) (async/timeout 1000)]))
                 (protocol/notifications conn)))
          (protocol/disconnect conn)
          (is (= (<!! (protocol/send-request conn "late" {})) response))))
      (finally
        (deliver release true)
        (protocol/disconnect conn)
        (.close (.sink pipe))))))

(deftest blocked-writer-cannot-stage-unbounded-output
  (let [pipe (Pipe/open)
        writing (promise)
        release (promise)
        out (proxy [ByteArrayOutputStream] []
              (flush [] (deliver writing true) @release))
        state (atom {:connection (protocol/initial-connection-state)})
        conn (protocol/connect (Channels/newInputStream (.source pipe)) out state)
        registry (Object.)
        ^java.util.concurrent.locks.ReentrantReadWriteLock barrier (:reply-barrier conn)
        stopped (promise)]
    (try
      (add-watch state stopped (fn [_ _ old new]
                                 (when (and (get-in old [:connection :running?])
                                            (not (get-in new [:connection :running?])))
                                   (deliver stopped [(Thread/holdsLock registry) (.getReadHoldCount barrier)]))))
      (let [rpc (protocol/send-request conn "first" {})]
        (is (= (deref writing 1000 false) true))
        (dotimes [_ 1024]
          (protocol/send-notification conn "queued" {}))
        (let [callback (protocol/send-request conn "overload" {} {:callback-registry registry})
              [response] (async/alts!! [rpc (async/timeout 1000)])]
          (is (= (get-in response [:error :data :code]) "outgoing_queue_full"))
          (is (= (first (async/alts!! [callback (async/timeout 1000)])) response))
          (is (= (deref stopped 1000 nil) [false 0]))
          (is (empty? (get-in @state [:connection :pending-requests])))
          (is (nil? (async/poll! (:outgoing-ch conn))) "The stopped connection must discard unwritten frames")))
      (finally
        (remove-watch state stopped)
        (deliver release true)
        (protocol/disconnect conn)
        (.close (.sink pipe))))))

(deftest closed-nio-input-completes-pending-requests-and-notification-drain
  (let [pipe (Pipe/open)
        state (atom {:connection (protocol/initial-connection-state)})
        conn (protocol/connect (Channels/newInputStream (.source pipe))
                               (ByteArrayOutputStream.) state)]
    (try
      (let [pending (protocol/send-request conn "ping" {})]
        (.close (.source pipe))
        (.join ^Thread (:read-thread conn) 5000)
        (is (not (.isAlive ^Thread (:read-thread conn))))
        (is (false? (get-in @state [:connection :running?])))
        (is (= (get-in (first (async/alts!! [pending (async/timeout 1000)]))
                       [:error :code])
               -32000))
        (let [notifications (protocol/notifications conn)
              [value port] (async/alts!! [notifications (async/timeout 1000)])]
          (is (= port notifications))
          (is (nil? value))))
      (finally
        (protocol/disconnect conn)
        (.close (.sink pipe))))))

(deftest test-send-request-timeout-clears-pending
  (testing "Timeout removes pending request entry"
    (let [state-atom (atom {:connection (protocol/initial-connection-state)})
          in (PipedInputStream.)
          _ (PipedOutputStream. in)
          out (ByteArrayOutputStream.)
          conn (protocol/connect in out state-atom)]
      (try
        (try
          (protocol/send-request! conn "ping" {} 10)
          (is false "Expected request timeout")
          (catch clojure.lang.ExceptionInfo e
            (is (re-find #"Request timeout" (ex-message e)))))
        (is (empty? (get-in @state-atom [:connection :pending-requests])))
        (finally
          (protocol/disconnect conn))))))

(deftest test-cancel-request-does-not-recreate-a-released-connection
  (let [state-atom (atom {:connection nil})
        response-ch (async/chan 1)
        conn {:state-atom state-atom}]
    (is (nil? (protocol/cancel-request! conn response-ch)))
    (is (= {:connection nil} @state-atom))
    (async/close! response-ch)))

(deftest test-send-request-with-nil-timeout-waits-unbounded
  (testing "nil disables the blocking request deadline"
    (let [state-atom (atom {:connection (protocol/initial-connection-state)})
          in (PipedInputStream.)
          server-out (PipedOutputStream. in)
          out (ByteArrayOutputStream.)
          conn (protocol/connect in out state-atom)
          result (future (protocol/send-request! conn "ping" {} nil))]
      (try
        (is (true? (wait-for #(seq (get-in @state-atom
                                           [:connection :pending-requests]))
                             500)))
        (let [request-id (first (keys (get-in @state-atom
                                              [:connection :pending-requests])))]
          (write-framed-json! server-out
                              {:jsonrpc "2.0"
                               :id request-id
                               :result {:messageId "unbounded"}}))
        (is (= {:message-id "unbounded"}
               (deref result 1000 ::timeout)))
        (finally
          (.close server-out)
          (protocol/disconnect conn))))))

(deftest test-rpc-error-data-preserves-source-key-spelling
  (testing "structured JSON-RPC error data remains opaque"
    (let [state-atom (atom {:connection (protocol/initial-connection-state)})
          in (PipedInputStream.)
          server-out (PipedOutputStream. in)
          out (ByteArrayOutputStream.)
          conn (protocol/connect in out state-atom)
          result (future
                   (try
                     (protocol/send-request! conn "session.send" {} nil)
                     (catch Throwable failure
                       failure)))]
      (try
        (is (true? (wait-for #(seq (get-in @state-atom
                                           [:connection :pending-requests]))
                             500)))
        (let [request-id
              (first
               (keys
                (get-in @state-atom [:connection :pending-requests])))]
          (write-framed-json!
           server-out
           {:jsonrpc "2.0"
            :id request-id
            :error {:code -32001
                    :message "Structured failure"
                    :data {:retryAfterMs 250
                           :nestedPayload {:userId 7}}}}))
        (let [failure (deref result 1000 ::timeout)]
          (is (instance? clojure.lang.ExceptionInfo failure))
          (is (= {:retryAfterMs 250
                  :nestedPayload {:userId 7}}
                 (get-in (ex-data failure) [:error :data]))))
        (finally
          (.close server-out)
          (protocol/disconnect conn))))))

(deftest raw-json-is-local-to-one-history-request
  (with-open [to-client (PipedOutputStream.)
              client-in (PipedInputStream. to-client)
              client-out (PipedOutputStream.)
              server-in (PipedInputStream. client-out)]
    (let [state (atom {:connection (protocol/initial-connection-state)})
          conn (protocol/connect client-in client-out state)
          reader (Channels/newChannel server-in)
          read-request #(#'protocol/parse-frame (#'protocol/read-frame reader (ByteBuffer/allocate 1)))
          params {:session-id "s1"}
          method "session.getMessages"
          raw-opts {:raw-json? true}
          raw (protocol/send-request-with-timeout conn method params 5000 raw-opts)
          ordinary (protocol/send-request conn method params)
          rejected (protocol/send-request conn method params raw-opts)
          event {"timestamp" "2026-01-01T00:00:00.000Z"
                 "futureField" 18446744073709551617N "future_field" nil
                 "data" [{"vendor/key" true "" false}]}
          reply (fn [ch] (first (async/alts!! [ch (async/timeout 2000)])))]
      (try
        (let [[a b c] (repeatedly 3 read-request)]
          (is (= (dissoc a :id) (dissoc b :id) (dissoc c :id)
                 {:jsonrpc "2.0" :method method :params {"sessionId" "s1"}}))
          (write-framed-json! to-client {:id (:id b) :result {:events [{"ordinaryKey" 1}]}})
          (write-framed-json! to-client {:id (:id c) :error {:code -32031 :data {"sourceKey" nil}}})
          (write-framed-json! to-client {:id (:id a) :result {:events [event]}})
          (is (= (reply raw) {:result {"events" [event]}}))
          (is (= (reply ordinary) {:result {:events [{:ordinary-key 1}]}}))
          (is (= (reply rejected) {:error {:code -32031 :data {:sourceKey nil}}})))
        (is (thrown? IllegalArgumentException (protocol/send-request conn "ping" {} raw-opts)))
        (finally
          (protocol/disconnect conn))))))

(deftest model-list-preserves-only-provider-metadata
  (let [state (atom {:connection (protocol/initial-connection-state)})
        metadata {"sourceKey" {"vendor/key" nil} "source_key" [18446744073709551617N]}]
    (with-open [to-client (PipedOutputStream.)
                client-in (PipedInputStream. to-client)]
      (let [conn (protocol/connect client-in (ByteArrayOutputStream.) state)]
        (try
          (let [response (protocol/send-request conn "models.list" {})
                id (ffirst (get-in @state [:connection :pending-requests]))]
            (write-framed-json! to-client
                                {:id id :result {:models [{:defaultReasoningEffort "low" :metadata metadata}
                                                          {:id "omitted"} {:id "null" :metadata nil}]
                                                 :decisionModels []}})
            (is (= (first (async/alts!! [response (async/timeout 1000)]))
                   {:result {:models [{:default-reasoning-effort "low" :metadata metadata}
                                      {:id "omitted"} {:id "null" :metadata nil}]
                             :decision-models []}})))
          (finally
            (protocol/disconnect conn)))))))

(deftest tool-search-metadata-preserves-the-json-schema
  (let [{:keys [conn ->client <-client]} (peer/open-connection {})
        schema {"properties" {"ticketCode" {"a/b" 1} "ticket_code" {"$ref" "#/$defs/a~1b"}}}]
    (try
      (let [reply (protocol/send-request conn "session.tools.getCurrentMetadata" {:session-id "s"})
            {:keys [id]} (peer/read-framed <-client)]
        (peer/write-framed! ->client {:id id :result {:tools [{:displayName "query" :input_schema schema}]}})
        (is (= (first (async/alts!! [reply (async/timeout 2000)]))
               {:result {:tools [{:display-name "query" :input-schema schema}]}})))
      (finally
        (protocol/disconnect conn)
        (.close ->client)
        (.close <-client)))))

(deftest test-async-send-request-timeout-clears-pending
  (testing "Async timeout resolves with an error and removes the pending request"
    (let [state-atom (atom {:connection (protocol/initial-connection-state)})
          in (PipedInputStream.)
          _ (PipedOutputStream. in)
          out (ByteArrayOutputStream.)
          conn (protocol/connect in out state-atom)]
      (try
        (let [result (<!! (protocol/send-request-with-timeout conn "ping" {} 10))]
          (is (= -32000 (get-in result [:error :code])))
          (is (= "Request timeout" (get-in result [:error :message])))
          (is (= {:method "ping" :timeout-ms 10}
                 (get-in result [:error :data]))))
        (is (empty? (get-in @state-atom [:connection :pending-requests])))
        (finally
          (protocol/disconnect conn))))))

(deftest interrupted-blocking-lookup-releases-only-its-own-pending-entry
  (let [{:keys [conn state-atom ->client <-client]} (peer/open-connection {})
        caller (promise)
        lookup (future (deliver caller (Thread/currentThread))
                       (try (protocol/send-request! conn "sessions.findByPrefix" {:prefix "12345678"} 10000)
                            (catch InterruptedException _ (.isInterrupted (Thread/currentThread)))))]
    (try
      (let [request (deref (future (peer/read-framed <-client)) 3000 nil)
            healthy (protocol/send-request conn "ping" {})
            ping (deref (future (peer/read-framed <-client)) 3000 nil)]
        (is (= (:method request) "sessions.findByPrefix"))
        (is (= (:method ping) "ping"))
        (.interrupt ^Thread (deref caller 3000 nil))
        (is (= (deref lookup 3000 ::timeout) true))
        (is (= (set (keys (get-in @state-atom [:connection :pending-requests]))) #{(:id ping)}))
        (peer/write-framed! ->client {:jsonrpc "2.0" :id (:id ping) :result {:message "healthy"}})
        (is (= (deref (future (<!! healthy)) 3000 ::timeout) {:result {:message "healthy"}})))
      (finally (protocol/disconnect conn) (.close ->client) (.close <-client)))))

(deftest test-send-request-timeout-awaits-reader-owned-response
  (testing "A blocking timeout cannot discard a response already claimed by the reader"
    (let [state-atom (atom {:connection (protocol/initial-connection-state)})
          in (PipedInputStream.)
          server-out (PipedOutputStream. in)
          out (ByteArrayOutputStream.)
          conn (protocol/connect in out state-atom)
          callback-entered (promise)
          release-callback (promise)
          timeout-signal (async/chan 1)
          cancel-attempt (promise)
          real-cancel-request! protocol/cancel-request!]
      (try
        (with-redefs [async/timeout (fn [^long _timeout-ms] timeout-signal)
                      protocol/cancel-request!
                      (fn [connection response-ch]
                        (let [removed? (real-cancel-request! connection response-ch)]
                          (deliver cancel-attempt {:removed? removed?})
                          removed?))]
          (let [result
                (future
                  (protocol/send-request!
                   conn
                   "mutate"
                   {}
                   10
                   {:on-response-inline
                    (fn [_]
                      (deliver callback-entered true)
                      @release-callback)}))]
            (is (true? (wait-for #(seq (get-in @state-atom
                                               [:connection :pending-requests]))
                                 500)))
            (let [request-id (first (keys (get-in @state-atom
                                                  [:connection :pending-requests])))]
              (write-framed-json! server-out
                                  {:jsonrpc "2.0"
                                   :id request-id
                                   :result {:messageId "reader-owned"}}))
            (is (true? (deref callback-entered 500 false)))
            (>!! timeout-signal :timeout)
            (is (= {:removed? nil}
                   (deref cancel-attempt 500 ::timeout)))
            (is (false? (realized? result)))
            (deliver release-callback true)
            (is (= {:message-id "reader-owned"}
                   (deref result 1000 ::timeout)))))
        (finally
          (deliver release-callback true)
          (.close server-out)
          (protocol/disconnect conn))))))

(deftest test-async-timeout-awaits-reader-owned-response
  (testing "An async timeout cannot replace a response already claimed by the reader"
    (let [state-atom (atom {:connection (protocol/initial-connection-state)})
          in (PipedInputStream.)
          server-out (PipedOutputStream. in)
          out (ByteArrayOutputStream.)
          conn (protocol/connect in out state-atom)
          callback-entered (promise)
          release-callback (promise)
          timeout-signal (async/chan 1)
          cancel-attempt (promise)
          real-cancel-request! protocol/cancel-request!]
      (try
        (with-redefs [async/timeout (fn [^long _timeout-ms] timeout-signal)
                      protocol/cancel-request!
                      (fn [connection response-ch]
                        (let [removed? (real-cancel-request! connection response-ch)]
                          (deliver cancel-attempt {:removed? removed?})
                          removed?))]
          (let [result-ch
                (protocol/send-request-with-timeout
                 conn
                 "mutate"
                 {}
                 10
                 {:on-response-inline
                  (fn [_]
                    (deliver callback-entered true)
                    @release-callback)})]
            (is (true? (wait-for #(seq (get-in @state-atom
                                               [:connection :pending-requests]))
                                 500)))
            (let [request-id (first (keys (get-in @state-atom
                                                  [:connection :pending-requests])))]
              (write-framed-json! server-out
                                  {:jsonrpc "2.0"
                                   :id request-id
                                   :result {:messageId "reader-owned"}}))
            (is (true? (deref callback-entered 500 false)))
            (>!! timeout-signal :timeout)
            (is (= {:removed? nil}
                   (deref cancel-attempt 500 ::timeout)))
            (is (nil? (async/poll! result-ch)))
            (deliver release-callback true)
            (is (= {:result {:message-id "reader-owned"}}
                   (deref (future (<!! result-ch)) 1000 ::timeout)))))
        (finally
          (deliver release-callback true)
          (.close server-out)
          (protocol/disconnect conn))))))

(deftest test-reader-normalization-failure-completes-blocking-request
  (let [state-atom (atom {:connection (protocol/initial-connection-state)})
        in (PipedInputStream.)
        server-out (PipedOutputStream. in)
        out (ByteArrayOutputStream.)
        conn (protocol/connect in out state-atom)
        timeout-signal (async/chan 1)]
    (try
      (with-redefs [async/timeout (fn [^long _timeout-ms] timeout-signal)]
        (let [result
              (future
                (try
                  (protocol/send-request!
                   conn "models.list" {} 10)
                  (catch Throwable failure
                    failure)))]
          (is (true? (wait-for #(seq (get-in @state-atom
                                             [:connection :pending-requests]))
                               500)))
          (let [request-id
                (first
                 (keys
                  (get-in @state-atom
                          [:connection :pending-requests])))]
            (write-framed-json! server-out
                                {:jsonrpc "2.0"
                                 :id request-id
                                 :result {:models ["malformed"]}}))
          (is (true? (wait-for #(empty? (get-in @state-atom
                                                [:connection :pending-requests]))
                               500)))
          (>!! timeout-signal :timeout)
          (let [failure (deref result 500 ::timeout)]
            (is (instance? clojure.lang.ExceptionInfo failure))
            (is (= -32603
                   (get-in (ex-data failure) [:error :code])))
            (future-cancel result))))
      (finally
        (.close server-out)
        (protocol/disconnect conn)))))

(deftest test-reader-normalization-failure-completes-async-request
  (let [state-atom (atom {:connection (protocol/initial-connection-state)})
        in (PipedInputStream.)
        server-out (PipedOutputStream. in)
        out (ByteArrayOutputStream.)
        conn (protocol/connect in out state-atom)
        timeout-signal (async/chan 1)]
    (try
      (with-redefs [async/timeout (fn [^long _timeout-ms] timeout-signal)]
        (let [result-ch
              (protocol/send-request-with-timeout
               conn "models.list" {} 10)
              result
              (future (<!! result-ch))]
          (is (true? (wait-for #(seq (get-in @state-atom
                                             [:connection :pending-requests]))
                               500)))
          (let [request-id
                (first
                 (keys
                  (get-in @state-atom
                          [:connection :pending-requests])))]
            (write-framed-json! server-out
                                {:jsonrpc "2.0"
                                 :id request-id
                                 :result {:models ["malformed"]}}))
          (is (true? (wait-for #(empty? (get-in @state-atom
                                                [:connection :pending-requests]))
                               500)))
          (>!! timeout-signal :timeout)
          (let [response (deref result 500 ::timeout)]
            (is (= -32603 (get-in response [:error :code])))
            (future-cancel result))))
      (finally
        (.close server-out)
        (protocol/disconnect conn)))))

(deftest test-cancel-request-clears-exact-pending-response
  (testing "cancellation atomically removes and closes only the matching request"
    (let [{:keys [conn state-atom ->client <-client]} (peer/open-connection {})
          response-ch (protocol/send-request conn "ping" {})]
      (try
        (is (true? (protocol/cancel-request! conn response-ch)))
        (is (async-protocols/closed? response-ch))
        (is (empty? (get-in @state-atom [:connection :pending-requests])))
        (is (nil? (protocol/cancel-request! conn response-ch)))
        (protocol/send-notification conn "barrier" {})
        (let [methods (future (mapv :method (repeatedly 2 #(peer/read-framed <-client))))]
          (try (is (= (deref methods 3000 ::timeout) ["ping" "barrier"]))
               (finally (future-cancel methods))))
        (finally
          (protocol/disconnect conn)
          (.close ->client)
          (.close <-client))))))

(deftest test-disconnect-resolves-pending-requests
  (testing "disconnect fails in-flight requests instead of hanging (A3)"
    (let [state-atom (atom {:connection (protocol/initial-connection-state)})
          in (PipedInputStream.)
          _ (PipedOutputStream. in)
          out (ByteArrayOutputStream.)
          conn (protocol/connect in out state-atom)
          resp-ch (protocol/send-request conn "ping" {})]
      (is (true? (wait-for #(seq (get-in @state-atom [:connection :pending-requests])) 200))
          "request should be registered while running")
      (protocol/disconnect conn)
      (let [result (async/alt!! resp-ch ([v] v)
                                (async/timeout 500) ([_] ::timeout))]
        (is (not= ::timeout result) "response channel must resolve on disconnect")
        (is (= -32000 (get-in result [:error :code]))))
      (is (empty? (get-in @state-atom [:connection :pending-requests]))))))

(deftest test-generic-reader-failure-resolves-pending-requests
  (testing "a non-IO reader exception fails every in-flight request"
    (let [entered (promise)
          release-read (promise)
          failure (IllegalStateException. "reader exploded")
          state-atom (atom {:connection (protocol/initial-connection-state)})
          in (controlled-exploding-input-stream entered release-read failure)
          out (ByteArrayOutputStream.)
          conn (protocol/connect in out state-atom)]
      (try
        (is (true? (deref entered 500 false)))
        (let [response-ch (protocol/send-request conn "ping" {})]
          (is (seq (get-in @state-atom [:connection :pending-requests])))
          (deliver release-read true)
          (let [result (async/alt!! response-ch ([value] value)
                                    (async/timeout 500) ([_] ::timeout))]
            (is (not= ::timeout result))
            (is (= -32000 (get-in result [:error :code])))
            (is (= "Connection error: reader exploded"
                   (get-in result [:error :message])))))
        (is (empty? (get-in @state-atom [:connection :pending-requests])))
        (finally
          (protocol/disconnect conn))))))

(deftest test-send-request-after-disconnect-fails-fast
  (testing "send-request after disconnect resolves with error, never hangs (A4)"
    (let [state-atom (atom {:connection (protocol/initial-connection-state)})
          in (PipedInputStream.)
          _ (PipedOutputStream. in)
          out (ByteArrayOutputStream.)
          conn (protocol/connect in out state-atom)]
      (protocol/disconnect conn)
      (let [resp-ch (protocol/send-request conn "ping" {})
            result (async/alt!! resp-ch ([v] v)
                                (async/timeout 500) ([_] ::timeout))]
        (is (not= ::timeout result) "send-request after disconnect must resolve")
        (is (= -32000 (get-in result [:error :code]))))
      (is (empty? (get-in @state-atom [:connection :pending-requests]))
          "no pending entry should be left registered"))))
