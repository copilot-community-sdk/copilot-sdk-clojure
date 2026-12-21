(ns copilot.sdk
  "Clojure client for the in-process Copilot runtime. Exchange immutable data
  over core.async channels. Resource acquisition and close block the caller."
  (:require [clojure.core.async :as a]
            [github.copilot-sdk.callback-results :as results]
            [github.copilot-sdk.native-client :as client]
            [github.copilot-sdk.teardown :as teardown]))

(defn open-client!!
  "Load the pinned runtime in this JVM and negotiate SDK protocol 4.
  Select :mode :coding-agent or :empty. In empty mode supply isolated
  storage. Client :github options set defaults for this client's runtime only.
  Prefer with-client when the lifetime fits a lexical scope."
  [options]
  (client/open-client! options))

(defn open-session!!
  "Create an owned session using grouped 2.x options. In :empty client mode
  supply an explicit [:tools :available-tools] allowlist, possibly []."
  [client options]
  (client/open-session! client options))

(defn resume-session!!
  "Open a new handle to a saved session. In a shared service, check the
  authenticated caller against the application's record of the owning user
  or tenant before passing the full ID. Neither the ID nor a model credential
  proves ownership. On shared runtime-owned storage, store full canonical UUIDs
  (the default for local sessions). Reject caller-supplied prefixes and do not
  assign custom IDs that look like abbreviated UUIDs: resume treats them as
  prefixes. With an application-owned session filesystem, the SDK passes the
  exact ID instead.
  Supply live callbacks and provider configuration again; saved model identity
  is not a credential registry.
  To answer new permission requests with respond!!, register a
  [:permissions :on-request] handler that returns {:kind :no-result}.
  To continue pending work, pass :continue-pending-work? true and retain the
  original request ID; the runtime does not re-emit pending permissions."
  [client session-id options]
  (client/resume-session! client session-id options))

(defn close!!
  "Detach a session without deleting history, or shut down an owned client.
  May block or throw; never call from a go block."
  [^java.lang.AutoCloseable resource]
  (.close resource))

(defn force-close!!
  "Release an owned client without waiting for runtime detach/shutdown RPCs.
  Still waits for the native callback safety barrier; never unloads live code."
  [client]
  (client/close-client! client false))

(defmacro with-client
  "Bind an open native client for the body, then shut it down. A body failure
  remains primary if shutdown also fails."
  [[binding options] & body]
  `(let [~binding (open-client!! ~options)]
     (teardown/with-cleanup #(close!! ~binding) ~@body)))

(defmacro with-session
  "Bind a new session for the body, then detach it. Finish or cancel any
  asynchronous work that owns this session before the body returns."
  [[binding client options] & body]
  `(let [~binding (open-session!! ~client ~options)]
     (teardown/with-cleanup #(close!! ~binding) ~@body)))

(defmacro with-resumed-session
  "Bind a resumed session for the body, then detach it. Check the caller's
  access before entering this scope, as for resume-session!!. A body failure
  remains primary if detach also fails."
  [[binding client id options] & body]
  `(let [~binding (resume-session!! ~client ~id ~options)]
     (teardown/with-cleanup #(close!! ~binding) ~@body)))

(defn session-id
  "Return the session ID that can be passed to resume-session!!."
  [session]
  (client/session-id session))

(defn session-info
  "Read the session ID and :capabilities (nil until reported). The workspace
  path, transcript recovery and permission mode result appear only if reported."
  [session]
  (client/session-info session))

(defn list-models
  "Read available models. Concurrent calls share a cache owned by this
  native client; a failed lookup is not cached."
  [client]
  (client/list-models client))

(defn lifecycle-events
  "Subscribe to runtime-reported client lifecycle events. Close the channel
  to unsubscribe; this does not detach any session."
  [client]
  (client/lifecycle-events client))

(defn extension-host-state-events
  "Subscribe to changed session IDs on this client's owned runtime.
  Subscribe before enabling notifications. Subscription alone does not enable
  them. Each channel buffers 64 IDs in arrival order; overflow or client close
  ends it with {:error ExceptionInfo}. Close the channel to unsubscribe.
  Consume with <!! on a thread you own for blocking application work."
  [client]
  (client/extension-host-state-events client))

(defn set-extension-host-state-notifications!
  "Enable or disable extension-state notifications on this owned runtime.
  Return a result channel that settles when the runtime acknowledges the change.
  Other application callbacks are unchanged. Disabling does not unsubscribe
  channels or discard notifications already received."
  [client enabled?]
  (client/set-extension-host-state-notifications! client enabled?))

(defn respond!!
  "Settle a pending :tool or :permission request. Pass :request-id and
  :result (or :error for a failed tool). An early permission answer waits
  up to ten seconds for the handler to abstain. Respond from an independent
  application thread; the handler must not wait for it. After submission,
  wait for the bounded outcome even if interrupted, and preserve the
  interrupt status."
  [session kind answer]
  (client/respond!! session kind answer))

(defn mcp-tool-result
  "Convert an MCP call result to a map that a tool handler can return.
  Supply a :content vector of blocks with string :type values (\"text\",
  \"image\", or \"resource\"). Set :is-error? to true for a failed call.
  Text is joined with newlines. Image :data and resource :blob must be
  canonical Base64. A resource blob without a :mime-type uses
  application/octet-stream; its :uri becomes the binary description."
  [result]
  (results/mcp-tool-result result))

(defn approve-all
  "Explicit permission handler for trusted, unmanaged use only. Abstains
  when the runtime requires managed approval; never enabled by default."
  [request invocation]
  (when (:managed-settings-enabled? invocation)
    (throw (ex-info "approve-all cannot be used with managed settings" {:type :managed-settings})))
  (if (and (contains? request :managed-approval-required)
           (not (false? (:managed-approval-required request))))
    {:kind :no-result}
    {:kind :approve-once}))

(defn accept-assisted-approval
  "Return this decision from a permission handler only when the invocation
  has :can-accept-assisted-approval? true. Approve once and attribute the
  decision to Assisted Permissions, not to a human or application policy."
  []
  {:kind :attributed :result {:kind :approve-once}
   :decision-context {:source :assisted-approval :surface :sdk :outcome :auto-approved}})

(defn status
  "Return the loaded runtime's version and negotiated SDK protocol version."
  [client]
  (client/status client))

(defn ping
  "Round-trip a control request to this client's runtime. Does not call a model."
  ([client] (client/ping client nil))
  ([client message] (client/ping client message)))

(defn last-session-id
  "Return a result channel for the most recently updated session ID, or nil if none."
  [client]
  (client/last-session-id client))

(defn auth-status
  "Return the runtime's authentication status on a channel. This does not
  sign in or grant access."
  [client]
  (client/auth-status client))

(defn session-metadata
  "Read metadata for one saved session on a result channel, or {:ok nil}
  when it is absent. Times are Instants; optional client names are retained."
  [client id]
  (client/session-metadata client id))

(defn list-sessions
  "Return a channel of session metadata. Optional filters use :cwd,
  :git-root, :repository and :branch."
  ([client] (client/list-sessions client {}))
  ([client filters] (client/list-sessions client filters)))

(defn delete-session!!
  "Delete a saved session from the client's default runtime store. Confirm
  its unique, exact ID with the runtime's listing before sending the delete.
  Refuse UUID prefixes, unlisted IDs (:session-delete-unconfirmed), and
  handles using another storage root. Refusal leaves the session's files intact.
  Acknowledgment invalidates the matching open handle. For application-owned
  storage, delete through the filesystem provider after closing the session."
  [client id]
  (client/delete-session!! client id))

(defn history
  "Return normalized session events, or their original JSON values with
  :raw. Raw history has string keys, original timestamps and exact integers."
  ([session] (client/history session false))
  ([session view]
   (case view
     :raw (client/history session true)
     :idiom (client/history session false)
     (throw (ex-info "Expected :raw or :idiom history" {:view view})))))

(defn send!
  "Submit a message. The channel delivers {:ok message-id} or {:error cause},
  then closes. Submission is not turn completion."
  [session message]
  (client/send! session message))

(defn start-turn!
  "Start one turn from a prompt string or message map. Return a one-shot
  result channel without waiting for the answer: `{:ok event}` for this
  request's final root assistant message, `{:ok nil}` for an ordinary turn
  with no reply, or `{:error cause}`. This is not a stream of progress events.
  :timeout-ms defaults to 60000. Close the channel if you abandon the wait:
  this can withdraw a prompt the writer has not claimed, but does not abort
  a turn already sent to the runtime."
  [session message]
  (client/start-turn! session message))

(defn send-and-wait!!
  "Start one turn and block the calling thread for its final assistant event
  (or nil for an ordinary turn with no reply). Throws on error or timeout.
  Takes the same message and deadline as start-turn!. Check for interruption
  at submission. If interruption withdraws the take, abandon this wait and
  throw InterruptedException with the flag set. Do not abort or resend.
  Inside go, take an already-started result with `<!` instead of blocking."
  [session message]
  (let [interrupted? (volatile! false)
        result (client/start-turn! session message interrupted?)]
    (teardown/with-cleanup #(a/close! result)
      (client/await!! result interrupted?))))

(defn abort!
  "Ask the runtime to abort active work on the session. The result channel
  delivers {:ok nil} on acknowledgment or {:error cause} on failure."
  [session]
  (client/abort! session))

(defn set-model!
  "Request a model change. The result channel delivers {:ok nil} on success.
  If the runtime needs a compaction decision, await!! throws ExceptionInfo
  with :type :model-switch-confirmation-required and the switch :result.
  Use switch-model! to answer it. Both operations wait for the runtime
  reply or session close, without a local timeout."
  ([session model] (set-model! session model {}))
  ([session model tuning] (client/change-model! session :set model tuning)))

(defn switch-model!
  "Change the model and return the runtime's outcome on a result channel.
  Inspect :status (:applied, :unchanged, :confirmation-required or :cancelled)
  and :deferred?. If confirmation is required, inspect :confirmation and
  repeat the request with :compaction-decision :compact or :cancel in tuning.
  A deferred change has not yet taken effect. There is no local timeout.
  A client can have 64 unanswered model switches, including set-model!."
  ([session model] (switch-model! session model {}))
  ([session model tuning] (client/change-model! session :switch model tuning)))

(defn set-tools!
  "Experimental. Replace the tools this client supplies to an open session.
  Pass the same definitions vector as at open or resume; [] removes them.
  Does not change the allowlist or grant permission. Replacements run in
  order. The result channel delivers {:ok nil} on acceptance or {:error cause}."
  [session definitions]
  (client/set-tools! session definitions))

(defn subscribe
  "Observe events from the whole session, including other turns. Use a turn's
  own result for its final reply. Close the subscription when done; this
  does not abort work or detach the session."
  [session]
  (client/subscribe session))

(defn log!
  "Append a session timeline entry. Optional :level is :info, :warning or
  :error; :ephemeral? omits it from saved history."
  ([session message] (client/log! session message {}))
  ([session message options] (client/log! session message options)))

(defn elicit!
  "Ask a capable host for structured input using :message and :requested-schema.
  The result contains :action (:accept, :decline or :cancel) and optional
  :content and :_meta maps with the host's original JSON member names.
  The schema's property names belong to the application. The request waits for
  a response or for the session to close; it has no SDK timer for human input.
  A client can have 64 unanswered outbound forms. An excess request returns
  :elicitation-capacity without sending a form."
  [session form]
  (client/elicit! session form))

(defn await!!
  "Block for one operation result. Return its value (including nil) or throw
  its error. If interruption withdraws the take, throw InterruptedException
  with the flag cleared. You can await the same operation again. If the take
  already claimed the result, deliver it and preserve the interrupt status.
  Inside a go block, use <! and inspect the result instead."
  [result]
  (client/await!! result))
