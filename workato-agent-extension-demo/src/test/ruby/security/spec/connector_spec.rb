# frozen_string_literal: true
#
# How to run this spec
# --------------------
# Whole suite, via Gradle — the matching JUnit test forks `bundle exec rspec`
# in this directory (uses the shared src/test/ruby/Gemfile):
#   ./gradlew :workato-agent-extension-demo:test \
#       --tests '*SecurityConnectorRspecTest'
#
# Narrow to one example — no Gradle wrapper for this, drop to the terminal:
#   cd src/test/ruby/security
#   bundle exec rspec                                       # whole file
#   bundle exec rspec -e 'posts the payload'                # one example by description
#   bundle exec rspec spec/connector_spec.rb:12             # one example by file:line
#
# From IDEA with the JetBrains Ruby plugin (Ultimate / RubyMine):
#   right-click the gutter triangle on describe/it. Make sure the RSpec
#   run-config template points Working directory at src/test/ruby/security
#   (VCR resolves cassette paths from CWD).
#
# From IDEA Community (no Ruby plugin): right-click SecurityConnectorRspecTest
# in the Java package → Run. The JUnit runner forks `bundle exec rspec` and
# streams its output to the test console.

CONNECTOR_PATH = File.expand_path('../../../../main/ruby/security/connector.rb', __dir__).freeze

RSpec.describe 'onprem security connector' do
  let(:settings) { Workato::Connector::Sdk::Settings.from_default_file }
  let(:connector) { Workato::Connector::Sdk::Connector.from_file(CONNECTOR_PATH, settings) }

  describe 'actions.sha256_digest' do
    it 'posts the payload to the agent and returns the signature it computed' do
      VCR.use_cassette('sha256_digest_hello') do
        output = connector.actions.sha256_digest.execute(settings, 'payload' => 'hello')
        expect(output).to be_a(Hash)
        expect(output['signature']).to match(/\A[0-9a-f]{64}\z/)
      end
    end

    it 'returns whatever signature the agent sends back' do
      VCR.use_cassette('sha256_digest_other') do
        output = connector.actions.sha256_digest.execute(settings, 'payload' => 'another')
        expect(output['signature']).to eq('1111111111111111111111111111111111111111111111111111111111111111')
      end
    end
  end

  describe 'test' do
    it 'pings the /ping endpoint and returns the truthy ping payload' do
      VCR.use_cassette('security_connection_test') do
        result = connector.test(settings)
        # The SDK treats any truthy return as a successful connection test; the Java
        # extension emits {"ok": true} from /ping so we pin the shape too.
        expect(result).to be_truthy
        expect(result['ok']).to be(true)
      end
    end
  end
end
