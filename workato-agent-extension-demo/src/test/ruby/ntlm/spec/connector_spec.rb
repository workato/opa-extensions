# frozen_string_literal: true
#
# How to run this spec
# --------------------
# Whole suite, via Gradle — the matching JUnit test forks `bundle exec rspec`
# in this directory (uses the shared src/test/ruby/Gemfile):
#   ./gradlew :workato-agent-extension-demo:test \
#       --tests '*NtlmConnectorRspecTest'
#
# Narrow to one example — no Gradle wrapper for this, drop to the terminal:
#   cd src/test/ruby/ntlm
#   bundle exec rspec                                       # whole file
#   bundle exec rspec -e 'builds user:pass@domain'          # one example by description
#   bundle exec rspec spec/connector_spec.rb:12             # one example by file:line
#
# From IDEA with the JetBrains Ruby plugin (Ultimate / RubyMine):
#   right-click the gutter triangle on describe/it. Make sure the RSpec
#   run-config template points Working directory at src/test/ruby/ntlm
#   (VCR resolves cassette paths from CWD).
#
# From IDEA Community (no Ruby plugin): right-click NtlmConnectorRspecTest
# in the Java package → Run. The JUnit runner forks `bundle exec rspec` and
# streams its output to the test console.

CONNECTOR_PATH = File.expand_path('../../../../main/ruby/ntlm/connector.rb', __dir__).freeze

RSpec.describe 'onprem ntlm connector' do
  let(:settings) { Workato::Connector::Sdk::Settings.from_default_file }
  let(:connector) { Workato::Connector::Sdk::Connector.from_file(CONNECTOR_PATH, settings) }

  describe 'methods.ntlm_auth_header' do
    it 'builds user:pass@domain/workstation when all fields are set' do
      expect(connector.methods.ntlm_auth_header(settings))
        .to eq('testuser:testpass@TESTDOMAIN/WS01')
    end

    it 'omits workstation when it is blank' do
      s = settings.merge('workstation' => '')
      expect(connector.methods.ntlm_auth_header(s))
        .to eq('testuser:testpass@TESTDOMAIN')
    end

    it 'omits both domain and workstation when domain is blank' do
      s = settings.merge('domain' => '', 'workstation' => '')
      expect(connector.methods.ntlm_auth_header(s))
        .to eq('testuser:testpass')
    end

    it 'ignores workstation when only workstation is set but domain is blank' do
      s = settings.merge('domain' => '', 'workstation' => 'WS42')
      expect(connector.methods.ntlm_auth_header(s))
        .to eq('testuser:testpass')
    end
  end

  describe 'actions.get' do
    it 'proxies the URL via the agent and returns the upstream body verbatim' do
      VCR.use_cassette('ntlm_get_ok') do
        output = connector.actions.get.execute(settings, 'url' => 'http://internal.example.com/data')
        expect(output).to eq('body' => 'upstream-ok')
      end
    end

    it 'returns whatever string the agent emits, including empty bodies' do
      VCR.use_cassette('ntlm_get_empty') do
        output = connector.actions.get.execute(settings, 'url' => 'http://internal.example.com/noop')
        expect(output).to eq('body' => '')
      end
    end
  end

  describe 'test' do
    it 'pings the agent endpoint and returns a truthy result' do
      VCR.use_cassette('ntlm_connection_test') do
        # The connector's test lambda does a lightweight probe through /request and
        # treats any non-raised response as success; pin the truthy contract so a
        # future regression that returns nil / false fails loudly.
        expect(connector.test(settings)).to be_truthy
      end
    end
  end
end
