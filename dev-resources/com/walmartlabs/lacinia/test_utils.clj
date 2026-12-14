(ns com.walmartlabs.lacinia.test-utils
  (:require
    [clojure.test :refer [is]]
    [clj-http.client :as client]
    [io.pedestal.interceptor :refer [interceptor]]
    [clojure.core.async :refer [timeout alt!! chan put!]]
    [clojure.java.io :as io]
    [clojure.edn :as edn]
    [com.walmartlabs.lacinia.util :as util]
    [com.walmartlabs.lacinia.schema :as schema]
    [com.walmartlabs.lacinia.resolve :refer [resolve-as]]
    [hato.websocket :as ws]
    [io.pedestal.log :as log]
    [charred.api :as json]
    [com.walmartlabs.lacinia.resolve :as resolve])
  (:import [java.nio HeapCharBuffer]))

(def *echo-context (atom nil))

(defn ^:private resolve-echo
  [context args _]
  (reset! *echo-context context)
  (let [{:keys [value error]} args
        error-map (when error
                    {:message "Forced error."
                     :status error})
        resolved-value {:value value
                        :method (get-in context [:request :request-method])}]
    (resolve-as resolved-value error-map)))

(def *ping-subscribes (atom 0))
(def *ping-cleanups (atom 0))
(def *ping-context (atom nil))

(defn ^:private stream-ping
  [context args source-stream]
  (swap! *ping-subscribes inc)
  (reset! *ping-context context)
  (let [{:keys [message count]} args
        runnable ^Runnable (fn []
                             (if (< count 1)
                               (source-stream (resolve/resolve-as nil {:message "count must be at least 1"}))
                               (dotimes [i count]
                                 (source-stream {:message (str message " #" (inc i))
                                                 :timestamp (System/currentTimeMillis)})
                                 (Thread/sleep 50)))

                             (source-stream nil))]
    (.start (Thread. runnable "stream-ping-thread")))
  ;; Return a cleanup fn:
  #(swap! *ping-cleanups inc))

(defn compile-schema
  []
  (-> (io/resource "sample-schema.edn")
      slurp
      edn/read-string
      (util/attach-resolvers {:resolve-echo resolve-echo
                              :resolve-fail (fn [_ _ _]
                                              (throw (IllegalStateException. "resolver exception")))})
      (util/attach-streamers {:stream-ping stream-ping})
      schema/compile))

(defn send-request
  "Sends a GraphQL request to the server and returns the response."
  ([query]
   (send-request :get query))
  ([method query]
   (send-request method query nil))
  ([method query vars]
   (-> {:method method
        :url "http://localhost:8888/graphql"
        :throw-exceptions false}
       (cond->
         (= method :get)
         (assoc-in [:query-params :query] query)

         (= method :post)
         (assoc-in [:headers "Content-Type"] "application/graphql")

         (= method :post-json)
         (->
           (assoc-in [:headers "Content-Type"] "application/json")
           (assoc :method :post
                  :body query))

         ;; :post-bad is like :post, but without setting the content type
         (#{:post :post-bad} method)
         (assoc :body query
                :method :post)

         vars
         (assoc-in [:query-params :variables] (json/write-json-str vars)))
       client/request
       (update :body #(try
                        (json/read-json % :key-fn keyword)
                        (catch Exception t
                          %))))))


(defn send-json-request
  ([method json]
   (send-json-request method json "application/json; charset=utf-8"))
  ([method json content-type]
   (send-json-request method "/graphql" json content-type))
  ([method path json content-type]
   (-> {:method method
        :url (str "http://localhost:8888" path)
        :throw-exceptions false
        :headers {"Content-Type" content-type}}
       (cond->
         (some? json) (assoc :body (json/write-json-str json)))
       client/request
       (update :body
               #(try
                  (json/read-json % :key-fn keyword)
                  (catch Exception t %))))))

(defn send-json-string-request
  ([method json]
   (send-json-string-request method json "application/json; charset=utf-8"))
  ([method json content-type]
   (-> {:method method
        :url "http://localhost:8888/graphql"
        :throw-exceptions false
        :headers {"Content-Type" content-type}
        :body json}
       client/request
       (update :body
               #(try
                  (json/read-json % :key-fn keyword)
                  (catch Exception t %))))))

(def ws-uri "ws://localhost:8888/graphql-ws")

(def ^:dynamic *messages-ch* nil)

(def ^:dynamic *session* nil)

(def *subscriber-id (atom 0))

(defn send-data
  [data]
  (log/debug :reason ::send-data :data data)
  (ws/send! *session*
            (json/write-json-str data)))

(defn send-init
  ([]
   (send-init nil))
  ([payload]
   (send-data {:type :connection_init
               :payload payload})))


(defn <message!!
  ([]
   (<message!! 75))
  ([timeout-ms]
   (alt!!
     *messages-ch* ([message] message)

     (timeout timeout-ms) ::timed-out)))

(defmacro expect-message
  [expected]
  `(is (= ~expected
          (<message!!))))

(defn subscriptions-fixture
  ([]
   (subscriptions-fixture ws-uri))
  ([uri]
   (fn [f]
     (log/debug :reason ::test-start :uri uri)
     (let [messages-ch (chan 10)
           session @(ws/websocket uri
                                  {:subprotocols ["graphql-ws"]
                                   :on-message (fn [_ ^HeapCharBuffer msg last?]
                                                 (let [message-text (.toString msg)]
                                                   (log/debug :reason ::receive :message message-text)
                                                   (put! messages-ch (json/read-json message-text :key-fn keyword))))
                                   :on-open (fn [_] (log/debug :reason ::connected))
                                   :on-close #(log/debug :reason ::closed :code %2 :message %3)
                                   :on-error (fn [_ error]
                                               (log/error :reason ::unexpected-error
                                                          :exception error))})]

       (binding [*session* session
                 ;; New messages channel on each test as well, to ensure failed tests don't cause
                 ;; cascading failures.
                 *messages-ch* messages-ch]
         (try
           (f)
           (finally
             (log/debug :reason ::test-end)
             (ws/close! session))))))))

(defn error-proof-interceptor
  "Error interceptor that records the last context / exception it has been called with."
  [proof]
  (interceptor
   {:name ::proof
    :error (fn [ctx ex]
             (reset! proof [ctx ex])
             (throw ex))}))
