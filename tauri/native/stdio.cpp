#include <QCoreApplication>
#include <QDir>
#include <QFile>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QMetaObject>

#include <cstdio>
#include <thread>

#ifdef Q_OS_WIN
#include <fcntl.h>
#include <io.h>
#endif

#include "core/daemon.h"

namespace
{
// The desktop app owns this process and both ends of the request/reply channel.
// Network peers can only use the existing authenticated LAN protocol.
class PinglyDaemon final : public Daemon
{
public:
    PinglyDaemon()
        : Daemon(nullptr)
    {
    }
    void askPairingConfirmation(Device *) override {}
    void reportError(const QString &, const QString &) override {}
    void sendSimpleNotification(const QString &, const QString &, const QString &, const QString &) override {}
    void quit() override {}
    KJobTrackerInterface *jobTracker() override { return nullptr; }
};

QString bounded(const QString &value, qsizetype limit)
{
    if (value.size() <= limit) {
        return value;
    }
    return value.left(value.at(limit - 1).isHighSurrogate() ? limit - 1 : limit);
}

QJsonObject dispatch(PinglyDaemon &daemon, const QJsonObject &request)
{
    const auto fail = [](const char *message) {
        return QJsonObject{{QStringLiteral("error"), QString::fromLatin1(message)}};
    };
    const auto ok = [](const QJsonValue &value = QJsonValue()) {
        return QJsonObject{{QStringLiteral("result"), value}};
    };
    const auto action = request.value(QStringLiteral("action")).toString();
    if (action == QStringLiteral("identity")) {
        const auto identity = QJsonDocument::fromJson(daemon.pinglyPairingIdentity().toUtf8());
        return identity.isObject() ? ok(identity.object()) : fail("The local pairing service is unavailable.");
    }
    if (action == QStringLiteral("peers") || action == QStringLiteral("paired_count")) {
        const bool pairedOnly = action == QStringLiteral("paired_count");
        const auto ids = daemon.devices(false, pairedOnly);
        if (ids.size() > 32) {
            return fail("Too many devices discovered. Narrow the network before pairing.");
        }
        if (pairedOnly) {
            return ok(int(ids.size()));
        }
        QJsonArray peers;
        for (const auto &id : ids) {
            const auto *peer = daemon.getDevice(id);
            const bool requested = peer->isPairRequested();
            const bool requestedByPeer = peer->isPairRequestedByPeer();
            peers.append(QJsonObject{
                {QStringLiteral("id"), id},
                {QStringLiteral("name"), bounded(peer->name(), 100)},
                {QStringLiteral("reachable"), peer->isReachable()},
                {QStringLiteral("paired"), peer->isPaired()},
                {QStringLiteral("requested"), requested},
                {QStringLiteral("requested_by_peer"), requestedByPeer},
                {QStringLiteral("verification"), (requested || requestedByPeer) ? bounded(peer->verificationKey(), 200) : QString()},
            });
        }
        return ok(peers);
    }

    auto *peer = daemon.getDevice(request.value(QStringLiteral("id")).toString());
    if (!peer) {
        return fail("Device is no longer available");
    }
    if (action == QStringLiteral("pairing")) {
        const auto operation = request.value(QStringLiteral("operation")).toString();
        if (operation == QStringLiteral("request") && peer->isReachable() && !peer->isPaired() && !peer->isPairRequested()
            && !peer->isPairRequestedByPeer()) {
            peer->requestPairing();
        } else if (operation == QStringLiteral("accept") && peer->isReachable() && peer->isPairRequestedByPeer()) {
            const auto verification = peer->verificationKey();
            if (verification.isEmpty() || verification != request.value(QStringLiteral("verification")).toString()) {
                return fail("Compare the current verification value again before accepting.");
            }
            peer->acceptPairing();
        } else if (operation == QStringLiteral("cancel") && (peer->isPairRequested() || peer->isPairRequestedByPeer())) {
            peer->cancelPairing();
        } else if (operation == QStringLiteral("unpair") && peer->isPaired()) {
            peer->unpair();
        } else {
            return fail("The pairing state changed. Refresh before continuing.");
        }
        return ok();
    }
    if (!peer->isPaired()) {
        return fail("Device is not paired");
    }
    if (action == QStringLiteral("send")) {
        return peer->sendEnvelope(request.value(QStringLiteral("envelope")).toString())
            ? ok()
            : fail("Paired device is offline or incompatible");
    }
    if (action == QStringLiteral("take")) {
        return ok(QJsonArray::fromStringList(peer->takeEnvelopes()));
    }
    return fail("Invalid LAN service request");
}

bool readRequest(QByteArray &line)
{
    constexpr int maxRequest = 256 * 1024;
    line.clear();
    for (int value = std::fgetc(stdin); value != EOF; value = std::fgetc(stdin)) {
        if (value == '\n') {
            return true;
        }
        if (line.size() >= maxRequest) {
            break;
        }
        line.append(char(value));
    }
    return false;
}
}

int runPinglyStdio(int argc, char **argv)
{
#ifdef Q_OS_WIN
    _setmode(_fileno(stdin), _O_BINARY);
    _setmode(_fileno(stdout), _O_BINARY);
#endif
    qputenv("SOLID_DISABLE_KDECONNECT", "1");
    QCoreApplication app(argc, argv);
    QCoreApplication::setApplicationName(QStringLiteral("pingora.daemon"));
    const QDir executable(QCoreApplication::applicationDirPath());
#ifdef Q_OS_MACOS
    const QDir plugins(executable.filePath(QStringLiteral("../PlugIns")));
#else
    const QDir plugins(executable.filePath(QStringLiteral("plugins")));
#endif
    if (plugins.exists(QStringLiteral("tls"))) {
        QCoreApplication::setLibraryPaths({plugins.absolutePath()});
#ifdef Q_OS_MACOS
        // Qt's OpenSSL backend consults this during its runtime library search.
        qputenv("DYLD_LIBRARY_PATH", QFile::encodeName(executable.filePath(QStringLiteral("../Frameworks"))));
#endif
    }
    // QCoreApplication decodes process arguments without losing Windows file names.
    const auto state = app.arguments().value(2);
    if (!QDir::isAbsolutePath(state) || !QDir().mkpath(state)) {
        return 1;
    }
    app.setProperty("pinglyStatePath", state);
    PinglyDaemon daemon;
    std::thread input([&] {
        QByteArray line;
        while (readRequest(line)) {
            const auto request = QJsonDocument::fromJson(line).object();
            QJsonObject reply;
            QMetaObject::invokeMethod(&daemon, [&] { reply = dispatch(daemon, request); }, Qt::BlockingQueuedConnection);
            auto bytes = QJsonDocument(reply).toJson(QJsonDocument::Compact);
            bytes.append('\n');
            if (std::fwrite(bytes.constData(), 1, size_t(bytes.size()), stdout) != size_t(bytes.size()) || std::fflush(stdout) == EOF) {
                break;
            }
        }
        QMetaObject::invokeMethod(&app, &QCoreApplication::quit, Qt::QueuedConnection);
    });
    const int result = app.exec();
    input.join();
    return result;
}
