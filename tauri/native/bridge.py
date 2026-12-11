#!/usr/bin/env python3
"""Apply the Pingly paired envelope adapter to the pinned private build tree."""
from pathlib import Path
import sys


def apply(source: Path):
    def patch(name, before, after, marker=None):
        p = source / name
        s = p.read_text()
        if (marker or after) in s:
            return
        if before not in s:
            raise RuntimeError(f'Pinned bridge context missing: {name}')
        p.write_text(s.replace(before, after, 1))

    patch('core/device.h', '#include <QString>', '#include <QString>\n#include <QStringList>')
    patch('daemon/CMakeLists.txt', 'add_executable(kdeconnectd kdeconnectd.cpp',
          'add_executable(kdeconnectd pingly_stdio.cpp kdeconnectd.cpp')
    patch('daemon/kdeconnectd.cpp', 'int main(int argc, char *argv[])\n{', '''int runPinglyStdio(int argc, char **argv);

int main(int argc, char *argv[])
{
    if (argc == 3 && qstrcmp(argv[1], "--pingly-stdio") == 0) {
        return runPinglyStdio(argc, argv);
    }''')
    patch('core/kdeconnectconfig.cpp', '#include <QDBusConnection>', '#include <QCoreApplication>\n#include <QDBusConnection>')
    patch('core/kdeconnectconfig.cpp', 'QDir KdeConnectConfig::baseConfigDir()\n{', '''QDir KdeConnectConfig::baseConfigDir()
{
    if (const auto *app = QCoreApplication::instance()) {
        const auto state = app->property("pinglyStatePath").toString();
        if (!state.isEmpty()) {
            return QDir(state);
        }
    }''')
    (source / 'daemon/pingly_stdio.cpp').write_bytes(Path(__file__).with_name('stdio.cpp').read_bytes())
    patch('core/daemon.cpp', '#include <QDBusMetaType>', '#include <QCoreApplication>\n#include <QDBusMetaType>',
          marker='#include <QCoreApplication>')
    patch('core/daemon.cpp', '''    QDBusConnection::sessionBus().registerService(QStringLiteral("io.github.wrestle_r.pingora"));
    QDBusConnection::sessionBus().registerObject(QStringLiteral("/modules/kdeconnect"), this, QDBusConnection::ExportScriptableContents);''', '''    if (!QCoreApplication::instance()->property("pinglyStatePath").isValid()) {
        QDBusConnection::sessionBus().registerService(QStringLiteral("io.github.wrestle_r.pingora"));
        QDBusConnection::sessionBus().registerObject(QStringLiteral("/modules/kdeconnect"), this, QDBusConnection::ExportScriptableContents);
    }''')
    patch('core/device.cpp', '#include <QSet>', '#include <QCoreApplication>\n#include <QSet>')
    patch('core/device.cpp', '    QDBusConnection::sessionBus().registerObject(dbusPath(), this, QDBusConnection::ExportScriptableContents | QDBusConnection::ExportAdaptors);', '''    if (!QCoreApplication::instance()->property("pinglyStatePath").isValid()) {
        QDBusConnection::sessionBus().registerObject(dbusPath(), this, QDBusConnection::ExportScriptableContents | QDBusConnection::ExportAdaptors);
    }''')
    patch('core/device.h', '    Q_SCRIPTABLE void requestPairing();', '''    // Local bus adapter; the existing service owns authenticated TLS sessions.
    Q_SCRIPTABLE bool sendEnvelope(const QString &json);
    Q_SCRIPTABLE QStringList takeEnvelopes();
    Q_SCRIPTABLE void requestPairing();''')
    patch('core/device.cpp', '#include <QSet>', '#include <QSet>\n#include <QJsonDocument>\n#include <QJsonObject>')
    patch('core/device.cpp', '    DeviceInfo m_deviceInfo;', '    QStringList m_pingoraEnvelopes;\n    DeviceInfo m_deviceInfo;')
    patch('core/device.cpp', 'void Device::privateReceivedPacket(const NetworkPacket &np)', '''bool Device::sendEnvelope(const QString &json)
{
    if (!isPaired() || !isReachable() || json.toUtf8().size() > 32768) return false;
    auto document = QJsonDocument::fromJson(json.toUtf8());
    if (!document.isObject()) return false;
    NetworkPacket packet(QStringLiteral("pingora.envelope"));
    packet.set(QStringLiteral("json"), json);
    return sendPacket(packet);
}

QStringList Device::takeEnvelopes()
{
    if (!isPaired() || !isReachable()) { d->m_pingoraEnvelopes.clear(); return {}; }
    QStringList batch;
    while (!d->m_pingoraEnvelopes.isEmpty() && batch.size() < 8)
        batch.append(d->m_pingoraEnvelopes.takeFirst());
    return batch;
}

void Device::privateReceivedPacket(const NetworkPacket &np)''')
    patch('core/device.cpp', '    } else if (isPaired()) {\n        const QList<KdeConnectPlugin *> plugins', '''    } else if (isPaired()) {
        if (np.type() == QStringLiteral("pingora.envelope")) {
            if (np.payload()) { np.payload()->close(); return; }
            const QString json = np.get<QString>(QStringLiteral("json"));
            if (json.toUtf8().size() > 32768 || d->m_pingoraEnvelopes.size() >= 128) return;
            if (!QJsonDocument::fromJson(json.toUtf8()).isObject()) return;
            d->m_pingoraEnvelopes.append(json);
            return;
        }
        const QList<KdeConnectPlugin *> plugins''')
    patch('core/device.cpp', '    KdeConnectConfig::instance().removeTrustedDevice(id());', '    d->m_pingoraEnvelopes.clear();\n    KdeConnectConfig::instance().removeTrustedDevice(id());')
    patch('core/device.cpp', '    if (d->m_deviceLinks.isEmpty()) {\n        reloadPlugins();', '    if (d->m_deviceLinks.isEmpty()) {\n        d->m_pingoraEnvelopes.clear();\n        reloadPlugins();')
    patch('core/daemon.h', '    Q_SCRIPTABLE QString selfId() const;', '''    Q_SCRIPTABLE QString selfId() const;
    Q_SCRIPTABLE QString pinglyPairingIdentity() const;''')
    patch('core/daemon.cpp', '#include <QDBusMetaType>', '''#include <QCryptographicHash>
#include <QDBusMetaType>
#include <QJsonDocument>
#include <QJsonObject>''')
    patch('core/daemon.cpp', 'void Daemon::forceOnNetworkChange()', '''QString Daemon::pinglyPairingIdentity() const
{
    for (auto *provider : d->m_linkProviders) {
        const auto *lan = qobject_cast<const LanLinkProvider *>(provider);
        if (!lan || !lan->tcpPort()) continue;
        const auto identity = KdeConnectConfig::instance().deviceInfo();
        const auto fingerprint = identity.certificate.digest(QCryptographicHash::Sha256).toHex();
        if (fingerprint.size() != 64) return {};
        const QJsonObject data{
            {QStringLiteral("device_id"), identity.id},
            {QStringLiteral("protocol"), identity.protocolVersion},
            {QStringLiteral("fingerprint"), QString::fromLatin1(fingerprint)},
            {QStringLiteral("port"), int(lan->tcpPort())},
        };
        return QString::fromUtf8(QJsonDocument(data).toJson(QJsonDocument::Compact));
    }
    return {};
}

void Daemon::forceOnNetworkChange()''', marker='QString Daemon::pinglyPairingIdentity() const')
    patch('core/daemon.cpp', '            {QStringLiteral("port"), int(lan->tcpPort())},',
          '''            {QStringLiteral("port"), int(lan->tcpPort())},
            {QStringLiteral("trusted_port"), int(lan->pinglyTrustedPort())},''')
    patch('core/backends/lan/lanlinkprovider.h', '    Server *m_server;', '''    Server *m_server;
    Server *m_pinglyTrustedServer;''')
    patch('core/backends/lan/lanlinkprovider.h', '    uint16_t tcpPort() const', '''    uint16_t pinglyTrustedPort() const;

    uint16_t tcpPort() const''')
    patch('core/backends/lan/lanlinkprovider.cpp', '    : m_server(new Server(this))', '''    : m_server(new Server(this))
    , m_pinglyTrustedServer(new Server(this))''')
    patch('core/backends/lan/lanlinkprovider.cpp',
          '    connect(m_server, &QTcpServer::newConnection, this, &LanLinkProvider::newTcpConnection);',
          '''    connect(m_server, &QTcpServer::newConnection, this, &LanLinkProvider::newTcpConnection);
    m_pinglyTrustedServer->setProxy(QNetworkProxy::NoProxy);
    connect(m_pinglyTrustedServer, &QTcpServer::newConnection, this, &LanLinkProvider::newTcpConnection);''')
    patch('core/backends/lan/lanlinkprovider.cpp', '    broadcastUdpDiscoveryPacket();', '''    m_pinglyTrustedServer->listen(QHostAddress::LocalHost, 0);
    broadcastUdpDiscoveryPacket();''')
    patch('core/backends/lan/lanlinkprovider.cpp', '    m_server->close();', '''    m_pinglyTrustedServer->close();
    m_server->close();''')
    patch('core/backends/lan/lanlinkprovider.cpp', 'void LanLinkProvider::newTcpConnection()', '''uint16_t LanLinkProvider::pinglyTrustedPort() const
{
    return m_pinglyTrustedServer->serverPort();
}

void LanLinkProvider::newTcpConnection()''')
    patch('core/backends/lan/lanlinkprovider.cpp', '''    while (m_server->hasPendingConnections()) {
        QSslSocket *socket = m_server->nextPendingConnection();''', '''    const bool trustedOnly = sender() == m_pinglyTrustedServer;
    auto *server = trustedOnly ? m_pinglyTrustedServer : m_server;
    while (server->hasPendingConnections()) {
        QSslSocket *socket = server->nextPendingConnection();
        socket->setProperty("pinglyTrustedOnly", trustedOnly);''')
    patch('core/backends/lan/lanlinkprovider.cpp', '''    const QString &deviceId = receivedPacket.get<QString>(QStringLiteral("deviceId"));

    bool isDeviceTrusted = KdeConnectConfig::instance().trustedDevices().contains(deviceId);''', '''    const QString &deviceId = receivedPacket.get<QString>(QStringLiteral("deviceId"));

    bool isDeviceTrusted = KdeConnectConfig::instance().trustedDevices().contains(deviceId);
    if (socket->property("pinglyTrustedOnly").toBool() && !isDeviceTrusted) {
        socket->abort();
        return;
    }''')
    # No dynamic plugin discovery: advertise only the paired adapter capability.
    p = source / 'core/pluginloader.cpp'
    s = p.read_text().replace('    QSet<QString> ret;\n    for (const KPluginMetaData &service : plugins)', '    QSet<QString> ret{QStringLiteral("pingora.envelope")};\n    for (const KPluginMetaData &service : plugins)')
    p.write_text(s)


if __name__ == '__main__':
    apply(Path(sys.argv[1]))
