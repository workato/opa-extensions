# Workato custom connector for the ConfigExtension on-prem agent extension.
#
# Companion for: src/main/java/com/workato/agent/extension/demo/config/ConfigExtension.java
# Agent endpoint: GET /ext/{profile}/show
#
# Demonstrates the Extension API's configuration surface — the extension reads
# the same two values via four different paths (profile Map, profile @Value,
# connection Map, connection @Value) and returns them all in one response.
#
# Workato Cloud injects the `X-Workato-Connection-Properties` header on every
# request it routes through the on-prem agent tunnel; the header carries the
# base64-encoded JSON of this connection's fields. The agent decodes it and
# makes each field visible through `getConnectionProperties()` and
# `@Value("${field-name}")`. This connector does NOT need to set that header
# itself — it is added by the Workato runtime on the cloud side.
#
# IMPORTANT: Workato only injects the header for connectors that opt in by
# declaring `opa_extension: true` inside the `connection:` block (see below).
# Without that flag the header is never sent, `getConnectionProperties()` on
# the agent side is empty, and `@Value("${username}")` falls back to the
# default. Keep the flag in sync with any connector that talks to an agent
# extension reading per-connection fields.

{
  title: 'On-prem config demo',
  secure_tunnel: true,

  connection: {
    # Opt in to the X-Workato-Connection-Properties header. Workato Cloud only
    # forwards this connection's fields to the on-prem agent (base64-encoded
    # JSON on every request) when this flag is `true`. Required for any
    # extension that reads `getConnectionProperties()` or @Value-binds a
    # connection field. Drop it and the agent sees an empty connection map.
    opa_extension: true,
    fields: [
      {
        name: 'profile',
        label: 'Extension profile',
        hint: 'Name of the on-prem ConfigExtension profile declared under ' \
          '<code>extensions:</code> in the agent <code>config.yml</code>.',
        optional: false
      },
      {
        name: 'username',
        label: 'Username',
        hint: 'Per-connection value. Workato Cloud forwards it to the agent in ' \
          'the <code>X-Workato-Connection-Properties</code> header; the extension ' \
          'reads it through <code>getConnectionProperties()</code> and ' \
          '<code>@Value(&quot;${username}&quot;)</code>.',
        optional: false
      }
    ],
    authorization: { type: 'none' }
  },

  test: ->(connection) {
    # Two-layer validation with different thresholds on purpose:
    #   * Client (here): strictly > 5 chars — quick feedback before the HTTP
    #     round trip, so an obviously-empty-ish value is rejected immediately.
    #   * Server (/check in ConfigExtension): strictly > 10 chars — the
    #     authoritative rule. A value in the 6..10 range sails past the
    #     client check and the server rejects it with HTTP 400 + {"error": ...}.
    # The after_error_response block pulls the server's `error` field out of
    # the JSON body so the Workato UI shows the actual cause on the Connect
    # button rather than the raw backend response.
    username = connection['username'].to_s
    error("Username must be longer than 5 characters (got #{username.length})") if username.length <= 5

    get("http://localhost/ext/#{connection['profile']}/check")
      .headers('X-Workato-Connector': 'enforce')
      .after_error_response(/.*/) do |_code, body, _headers, message|
      payload = (parse_json(body) rescue nil) || {}
      error(payload['error'].presence || "#{message}: #{body}")
    end
  },

  actions: {
    show: {
      title: 'Show configuration',
      subtitle: 'Return both profile and connection values via four read paths',
      description: "Read the <span class='provider'>greeting</span> (profile) and " \
        "<span class='provider'>username</span> (connection) via Map and @Value on the agent",

      input_fields: ->(_) {
        [
          {
            name: 'note',
            label: 'Note',
            hint: 'Arbitrary per-action text. Forwarded to the agent as the ' \
              '<code>note</code> query parameter; the extension echoes it back under ' \
              'the same key so you can verify the round trip.',
            optional: true
          }
        ]
      },

      output_fields: ->(_) {
        [
          { name: 'profileName', label: 'Profile name' },
          { name: 'greetingFromProfileMap', label: 'greeting (profile Map)' },
          { name: 'greetingFromValue', label: 'greeting (@Value plain field)' },
          { name: 'usernameFromConnectionMap', label: 'username (connection Map)' },
          { name: 'usernameFromValue', label: 'username (@Value method param)' },
          { name: 'note', label: 'Echoed note (per-action input)' },
          { name: 'connectionContentHash', label: 'ConnectionProperties.contentHash()' }
        ]
      },

      execute: ->(connection, input) {
        # Second positional arg to `get` becomes query string. The agent reads
        # it via `@RequestParam("note")` and echoes it back verbatim.
        get("http://localhost/ext/#{connection['profile']}/show", note: input['note'])
          .headers('X-Workato-Connector': 'enforce')
          .after_error_response(/.*/) do |_code, body, _headers, message|
          error("show failed: #{message}. Response: #{body}")
        end
      },

      sample_output: ->(_connection, _input) {
        {
          'profileName' => 'config',
          'greetingFromProfileMap' => 'Hello',
          'greetingFromValue' => 'Hello',
          'usernameFromConnectionMap' => 'Victor',
          'usernameFromValue' => 'Victor',
          'note' => 'hello from the recipe',
          'connectionContentHash' => '0' * 64
        }
      }
    }
  }
}
