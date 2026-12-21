# LeapLink

CarPlay e Android Auto na central dos Leapmotor, com foco no C10. Faz a projeção
por cabo USB e sem fio, leva o mapa para o painel do motorista, trata os
controles do volante e o áudio nos dois sentidos.

O núcleo de projeção deriva do OpenAutoLink (revisão
`7370000fc132bac6b6a47c6dae7292d26badbec9`) e é distribuído sob a GPLv3.

## Compilar

O build nativo (aasdk, via JNI) depende do submódulo e das bibliotecas do NDK.

```sh
git clone --recurse-submodules <url-do-repo>
# se já clonou sem --recurse-submodules:
git submodule update --init

# Boost/OpenSSL para o aasdk, compilados para o NDK
./scripts/setup-ndk-deps.sh
./scripts/build-openssl-android.sh

./gradlew assembleDebug
```

O `assembleDebug` usa a chave de depuração padrão do Android, sem nenhum
segredo. Para um release sem assinatura, use `-PoalBuilderUnsigned=true`; para
assinar, aponte a sua própria chave em `secrets/` (essa pasta fica fora do
controle de versão).

Alvo: arm64-v8a, Android 11 (minSdk/NDK platform 30).

## O que está aqui

O aplicativo Android: a projeção de CarPlay e Android Auto, o áudio, o vídeo, o
painel do motorista, os controles e o registro de logs do próprio app.

Não estão aqui, porque não fazem parte do aplicativo em si: o servidor de
ativação e licença, o backend de doações, a coleta de telemetria e as sondagens
de pesquisa, e o material de assinatura. O envio de logs para suporte continua
no app, e só acontece quando o usuário escolhe enviar.

## Licença e origem

GPLv3 — veja [LICENSE](LICENSE). As dependências e atribuições, incluindo os
trechos vindos do OpenAutoLink, do aasdk e do módulo `shared` do DiPlay, estão
em [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md). A documentação de origem
usada pelos testes de contrato está em [docs/upstream](docs/upstream/NOTICE.md).
