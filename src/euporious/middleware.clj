(ns euporious.middleware
  (:require [com.biffweb.ring :as biff.ring]
            [euporious.auth :as auth]
            [euporious.lib :as lib]
            [muuntaja.middleware :as muuntaja]
            [ring.middleware.anti-forgery :as csrf]
            [ring.middleware.defaults :as rd]
            [ring.middleware.multipart-params.byte-array :as mp-bytes]
            [rum.core :as rum]))

(defn wrap-signed-in [handler]
  (fn [{:keys [session] :as ctx}]
    (if (some? (:uid session))
      (handler ctx)
      {:status 303
       :headers {"location" "/signin?error=not-signed-in"}})))

(def max-upload-bytes (* 20 1024 1024))

;; Runs outside lib/wrap-render-rum (wrap-defaults is the outermost wrapper),
;; so the body must be fully rendered HTML, not a rum vector.
(defn file-too-large-handler
  ([_req]
   {:status 413
    :headers {"content-type" "text/html; charset=utf-8"}
    :body (rum/render-static-markup
           [:html
            [:body
             [:div {:style {:max-width "36rem" :margin "4rem auto" :font-family "sans-serif"}}
              [:h1 {:style {:font-size "1.25rem" :font-weight "bold"}}
               "File too large"]
              [:p "The uploaded file exceeds the 20 MiB limit."]
              [:p [:a {:href "javascript:history.back()"} "Go back"]]]]])})
  ([req respond _raise]
   (respond (file-too-large-handler req))))

(defn wrap-site-session
  "Ties a signed-in session to the site it was created on.

  Sessions are cookies, which browsers already keep per host, but a cookie
  copied to another host would otherwise be accepted there. On the way in, a
  :uid from another site (or from before this check existed) is dropped; on
  the way out, every session that carries a :uid is tagged with the site."
  [handler]
  (fn [{:keys [site session] :as req}]
    (let [site-id (:id site)
          req     (if (and (:uid session) (not= site-id (:site session)))
                    (update req :session dissoc :uid)
                    req)
          resp    (handler req)]
      (if (some-> resp :session :uid)
        (assoc-in resp [:session :site] site-id)
        resp))))

(defn wrap-site-defaults [handler]
  (-> handler
      lib/wrap-render-rum
      csrf/wrap-anti-forgery
      auth/wrap-existing-user
      wrap-site-session
      biff.ring/wrap-session
      muuntaja/wrap-params
      muuntaja/wrap-format
      (rd/wrap-defaults (-> rd/site-defaults
                            (assoc-in [:security :anti-forgery] false)
                            (assoc-in [:responses :absolute-redirects] true)
                            (assoc :session false)
                            (assoc :static false)
                            ;; Uploads stay in memory (never touch disk) and are
                            ;; hard-capped; the OTS forms are the only multipart users.
                            (assoc-in [:params :multipart]
                                      {:store (mp-bytes/byte-array-store)
                                       :max-file-size max-upload-bytes
                                       :max-file-count 5
                                       :error-handler file-too-large-handler})))))

(defn wrap-api-defaults [handler]
  (-> handler
      muuntaja/wrap-params
      muuntaja/wrap-format
      (rd/wrap-defaults rd/api-defaults)))

(defn wrap-base-defaults [handler]
  (-> handler
      lib/wrap-https-scheme
      biff.ring/wrap-resource
      biff.ring/wrap-internal-error
      biff.ring/wrap-ssl
      biff.ring/wrap-log-requests))
