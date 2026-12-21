(ns permission-policy
  "Decide each tool call before it runs. The permission handler approves only
  the known tool, and rejects a lookup of the private entry; that tool call
  never runs, and the model receives the refusal."
  (:require [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h]))

(def lookup-language
  {:name "lookup_language" :description "Look up a programming language in the demo catalog."
   :parameters {:type "object" :properties {:language {:type "string"}} :required ["language"]}
   :handler (fn [{:keys [language]} _]
              (println "Tool lookup_language:" language)
              "No entry in the example catalog.")})

(defn- decide [{:keys [kind tool-name args]} {:keys [can-accept-assisted-approval? host-auto-approval-allowed?]}]
  (cond
    (not= ["custom-tool" "lookup_language"] [kind tool-name]) {:kind :reject}
    ;; equalsIgnoreCase does not depend on the JVM's locale.
    (.equalsIgnoreCase "private" (str (:language args)))
    (do (println "Permission: rejected" tool-name "for" (:language args))
        {:kind :reject :feedback "The private catalog is not available."})
    can-accept-assisted-approval? (copilot/accept-assisted-approval)
    host-auto-approval-allowed? {:kind :attributed :result {:kind :approve-once}
                                :decision-context {:source :host-policy :surface :sdk :outcome :auto-approved}}
    :else {:kind :user-not-available}))

(def config
  {:client {:mode :empty :base-directory "target/copilot-demo"
            :github {:use-logged-in-user? true}}
   :session {:tools {:available-tools ["custom:lookup_language"] :definitions [lookup-language]}
             :permissions {:on-request decide}}})

(defn -main []
  (let [prompt "Call lookup_language for private. If it is denied, report that and stop."]
    (println "You:" prompt)
    (println "Assistant:" (h/query-once!! config prompt))))
