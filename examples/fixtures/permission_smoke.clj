(ns fixtures.permission-smoke
  "Run permission-bash against the local model that permission_smoke.py serves."
  (:require [byok-provider]
            [fixtures.local-model :as local-model]
            [permission-bash]))

(defn -main []
  (let [provider (select-keys (byok-provider/session-options (System/getenv)) [:model :inference :github])]
    (local-model/install! {:client #(assoc-in % [:github :use-logged-in-user?] false)
                           :session #(merge % provider)}))
  (permission-bash/-main))
