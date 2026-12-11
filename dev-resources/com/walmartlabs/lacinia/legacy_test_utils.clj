(ns com.walmartlabs.lacinia.legacy-test-utils
  "Test server for the namespaces built on the io.pedestal.http (service map) API,
  com.walmartlabs.lacinia.pedestal and com.walmartlabs.lacinia.pedestal2.

  Kept apart from com.walmartlabs.lacinia.test-utils so that the tests of the connector-based
  namespaces (pedestal3, subscriptions2) also run on Pedestal 1.0, which removes io.pedestal.http."
  (:require
    [io.pedestal.http :as http]
    [com.walmartlabs.lacinia.pedestal :as lp]
    [com.walmartlabs.lacinia.test-utils :refer [compile-schema *ping-subscribes *ping-cleanups]]))

(defn make-service
  "The special option :indirect-schema wraps the schema in a function; this exercises some
  logic that allows a compiled schema to actually be a function that returns the compiled schema."
  [options options-builder]
  (let [schema (-> (compile-schema)
                   (cond-> (:indirect-schema options) constantly))
        options' (merge options
                        (options-builder schema))]
    (lp/service-map schema options')))

(defn test-server-fixture
  "Starts up the test server as a fixture."
  ([options]
   (test-server-fixture options (constantly {})))
  ([options options-builder]
   (fn [f]
     (reset! *ping-subscribes 0)
     (reset! *ping-cleanups 0)
     (let [service (-> (make-service options options-builder)
                       http/create-server
                       http/start)]
       (try
         (f)
         (finally
           (http/stop service)))))))
