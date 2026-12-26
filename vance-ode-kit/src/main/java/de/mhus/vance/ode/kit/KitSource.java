/*
 * Copyright 2026 Mike Hummel
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package de.mhus.vance.ode.kit;

/**
 * The one interface an application implements to serve its own kit to
 * Vancetope.
 *
 * <p>Publish an implementation as a bean and this module serves the REST
 * contract over it. Several beans are normal — one per kit — and they are
 * dispatched by {@link #id()}.
 *
 * <p>The caller asks for a kit when a person installs or updates it, so
 * <b>{@link #build} answers in seconds</b>: somebody is waiting on it.
 *
 * <p>Implementations must be safe to call from multiple threads. For the common
 * case of a fixed set of files see {@link StaticKitSource}.
 */
public interface KitSource {

    /**
     * How the kit is addressed. Cheap, and stable across restarts and across
     * versions of this application: a reader stores it as the origin of what it
     * installed, so renaming it forks the installation instead of updating it.
     */
    String id();

    /**
     * Assemble the kit for one request.
     *
     * <p>The request has already been routed: {@code request.kit()} equals this
     * source's {@link #id()}. What the request says about tenant and project is
     * free to shape the result — that is the reason this is a call and not a
     * static file — but nothing obliges it to.
     *
     * <p>Placeholders are <b>not</b> substituted here. Put {@code {{ accessUrl }}}
     * in a file and list that file under {@code render:} in {@code kit.yaml};
     * the reader fills it in. Substituting here would work for exactly this
     * caller and silently produce a kit tied to it.
     *
     * <h2>Shipping a credential</h2>
     * A file at {@code settings/<key>.yaml} becomes a project setting on the
     * reader. To hand over an API key of this application, write it as an
     * encrypted type and say that the value is the credential itself:
     *
     * <pre>{@code
     * type: PASSWORD
     * encoding: plain
     * value: "sk-live-abc"
     * description: "..."
     * }</pre>
     *
     * <p><b>{@code encoding: plain} is what makes this work, and it is
     * accepted only from an Ode source.</b> Without the line the reader
     * expects {@code value} to be a vault blob and asks for a password to
     * open it — which nobody can supply, because an Ode source has no
     * vault password to give. The result is not an error but an absent setting, and the
     * first symptom is an opaque 401 from whatever the kit configured. That
     * exception exists because an Ode bundle is built per request and handed
     * to an authenticated caller over TLS: there is no stored copy for a
     * vault password to protect.
     *
     * <p>Two consequences worth designing around. <b>A delivered credential
     * is written once</b>, when the project has none, and never touched
     * again — an install that reset a key somebody rotated would be an
     * outage. And <b>an unset key belongs omitted, not shipped empty</b>: an
     * empty value installs a permanent blank that no later configuration
     * corrects, because of the rule just stated.
     *
     * <p>A configuration document should <em>reference</em> the setting
     * ({@code {{secret:<key>}}}) rather than carry the value: documents are
     * readable by anyone with project READ, appear over WebDAV and travel in
     * an export. Note that a file listed under {@code render:} is run through
     * a template engine first, where {@code {{secret:…}}} is a syntax error —
     * wrap it in {@code {% verbatim %}}.
     */
    OdeKitBundle build(OdeKitBuildRequest request);
}
