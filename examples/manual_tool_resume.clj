(ns manual-tool-resume
  "Finish one tool call across three client lifetimes. The application saves
  the pending request IDs, resumes the session in a new client, and answers.
  The tool has no handler, so the application answers it with respond!!."
  (:require [clojure.core.async :as a]
            [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h]))

(def client-options
  {:mode :empty :base-directory "target/copilot-demo" :github {:use-logged-in-user? true}})

(def parcel-status
  {:name "parcel_status" :description "Read the shipping status of a parcel."
   :parameters {:type "object" :properties {:parcel {:type "string"}} :required ["parcel"]}})

;; Register on create and resume. :no-result leaves new requests pending for respond!!.
(def session-options
  {:tools {:available-tools ["custom:parcel_status"] :definitions [parcel-status]}
   :permissions {:on-request (constantly {:kind :no-result})}})

;; :continue-pending-work? keeps the saved requests open when the session resumes.
(def resume-options (assoc session-options :continue-pending-work? true))

(defn- wait-for [events type]
  (let [timeout (a/timeout 60000)]
    (loop []
      (let [[event port] (a/alts!! [events timeout])]
        (cond
          (= port timeout) (throw (ex-info "Timed out" {:waiting-for type}))
          (nil? event) (throw (ex-info "The subscription closed" {:waiting-for type}))
          (:error event) (throw (:error event))
          (= type (:type event)) (:data event)
          (#{:copilot/session.error :copilot/session.idle} (:type event))
          (throw (ex-info "The turn ended first" {:waiting-for type :event event}))
          :else (recur))))))

(defn -main []
  (let [[id permission-id]
        (copilot/with-client [client client-options]
          (copilot/with-session [session client session-options]
            (h/with-subscription [events session]
              (copilot/await!! (copilot/send! session "Call parcel_status once with parcel NW-17. Then report its status."))
              (let [{:keys [request-id permission-request approval-policy]} (wait-for events :copilot/permission.requested)]
                ;; Check the request now: client 2 approves it by ID alone.
                (when-not (and (true? (:host-auto-approval-allowed approval-policy))
                               (= {:kind "custom-tool" :tool-name "parcel_status" :args {:parcel "NW-17"}}
                                  (select-keys permission-request [:kind :tool-name :args])))
                  (throw (ex-info "Unexpected permission request" {:request permission-request})))
                (println "Client 1: closing with the permission request pending.")
                [(copilot/session-id session) request-id]))))
        tool-request-id
        (copilot/with-client [client client-options]
          (copilot/with-resumed-session [session client id resume-options]
            (h/with-subscription [events session]
              (copilot/respond!! session :permission
                                 {:request-id permission-id :result {:kind :approve-once}
                                  :decision-context {:source :host-policy :surface :sdk :outcome :auto-approved}})
              (let [{:keys [request-id arguments]} (wait-for events :copilot/external_tool.requested)]
                (when-not (= {:parcel "NW-17"} arguments)
                  (throw (ex-info "Unexpected tool call" {:arguments arguments})))
                (println "Client 2: approved; closing with the tool call pending.")
                request-id))))]
    (copilot/with-client [client client-options]
      (copilot/with-resumed-session [session client id resume-options]
        (h/with-subscription [events session]
          (copilot/respond!! session :tool {:request-id tool-request-id :result "in transit"})
          (println "Client 3: answered the tool call.")
          (wait-for events :copilot/session.idle)
          (println "Assistant:" (->> (copilot/await!! (copilot/history session))
                                     (filter #(= :copilot/assistant.message (:type %)))
                                     last :data :content)))))))
