[English](README.md) | Português (BR)

# ExyVolt

Gerenciador de tensão, frequência, governadores e energia/térmico para aparelhos Samsung Exynos com root, desenvolvido em Kotlin e Jetpack Compose.

> [!NOTE]
> **Estágio Beta (`0.0.6-beta`)**: o ExyVolt interage diretamente com tabelas de tensão DVFS (`fvmap`), políticas térmicas e módulos de kernel Exynos. Leia [SECURITY.md](SECURITY.md) antes de aplicar alterações de tensão ou térmico.

## Aparelhos e SoCs Suportados

O ExyVolt empacota módulos de kernel GKI específicos por SoC Exynos e ramo KMI do Android. Chips ainda não suportados conseguem executar diagnósticos somente leitura e gerar um log de suporte higienizado para facilitar o porte.

| SoC | Código | GKI KMI | GPU | Auto-Sweep | Trilhos do PMIC (`te_rail`) | Qualidade do Silício |
| --- | --- | --- | --- | --- | --- | --- |
| **Exynos 2600** | `s5e9965` | `android16-6.12` (KMI 6, 4k) | Xclipse 960 | CLDVFS ponto a ponto + 3D | Tabela de reguladores ESCA | ASV-G3 completo + fusíveis/OPP |
| **Exynos 2400** | `s5e9945` | `android14-6.1` (KMI 11) | Xclipse 940 | SegmentSweep por clock + 3D | Tensão pedida no ACPM + minlock | ASV completo + ECT `V*`/OPP |
| **Exynos 1580** | `s5e8855` | `android15-6.6` (KMI 8, 4k) | Xclipse 540 | SegmentSweep por clock + 3D | Tabela de reguladores ESCA | ASV completo (`+modify`) + ECT/OPP |
| **Exynos 1480** | `s5e8845` | `android14-6.1` (KMI 11) | Xclipse 530 | SegmentSweep por clock + 3D | Tensão pedida (`0x17E0`) + minlock | ASV completo (`+modify`) + ECT `V*`/OPP |

## Recursos

- **Auto-Sweep e Undervolt de GPU**:
  - Mede cada clock da GPU em passos de 6,25 mV até a parede de vazão do CLDVFS ou o primeiro erro (`PointSweep` no Exynos 2600; `SegmentSweep` interpolado nos Exynos 2400, 1580 e 1480), com kernel compute VALU/SFU/LDS cobrindo 100% das lanes e checksum 64-bit por amostra, seguido de validação 3D de 100% do framebuffer comparada a uma referência de fábrica.
  - Guardas multicamada verificam residência real por clock (`gpu_clock_stats` / `time_in_state`), teto térmico TMU e SIOP, integridade da `fvmap` ao vivo em SRAM, disparos do `te_gguard`, contadores somente leitura `gpu_info`, falhas `sgpu` incrementais no `dmesg` e `GLES32.glGetGraphicsResetStatus()`.
  - Sem curvas prontas embutidas: toda curva é medida no próprio aparelho e vinculada por impressão digital à tabela `fvmap` de fábrica.
  - `GuardTimeline` atribui travamentos atrasados do timeout da `sgpu` ao passo correto; `SweepCrash` detecta reinícios ou encerramentos no meio da varredura, coleta diagnósticos pós-boot (`reset_reason`, `boot_reset`, `last_kmsg`) e grava limites por clock para as próximas execuções.
  - Toda aplicação de tensão exige **confirmação em 15 segundos** (com reversão automática) e arma o `te_gguard`, uma guarda via kprobe que restaura a tensão de fábrica da GPU *antes* de `amdgpu_device_gpu_recover` rodar.
  - Módulo opcional de boot para KernelSU / Magisk com **proteção anti-bootloop de 10 minutos** (uma falha de boot dentro da janela bloqueia os próximos boots até ser zerada; undervolt manual de CPU nunca é aplicado no boot).
- **Silicon DNA**:
  - Mede a economia real da curva gerada pelo Sweep no clock escolhido pelo usuário (incluindo clocks interpolados nos Exynos 2400/1580, ou escolha automática proporcional à faixa segura) usando carga 3D de rasterização pura adaptada por tier (Deferred PBR, sombras suaves, luzes dinâmicas clusterizadas, Compute e Bloom — `1440p`/48 luzes nas Xclipse 960/940; `1080p`/32 luzes nas Xclipse 540/530), 8 blocos alternados A-B-B-A com integração por bordas do fuel gauge, filtro simétrico de surtos externos, telemetria de CPU por segmento, resfriamento automático entre blocos em clocks altos, temperatura pareada Fábrica → Curva, intervalo de confiança de 95% (t de Student) e compartilhamento da ficha `.png` + log `.txt` por bloco.
  - Usa o contador de carga de 32 bits do fuel gauge MAX77775 (`QH:QL`) quando disponível, com fallback para a corrente amostrada do driver (`s2mf301`), e compartilha uma ficha PNG 1080×1350 localizada direto pelo menu de compartilhamento do Android.
- **Raio-X (Energia e Silício)**:
  - Potência por bloco em tempo real (~1 s) alinhada à energia da bateria integrada em hardware (contador de carga `QH:QL` do MAX77775 nos Exynos 2600/2400, média trapezoidal no ADC nos Exynos 1580/1480), atribuição contínua por conservação de energia invariante à escala do Device Tree (`SocAttribution`) com linha de base viva compensada pelo brilho da tela, utilização de GPU sem IFPO nos Exynos 2400/1480, corrente de trilho corrigida pelo rendimento do PMIC e calibração opcional dos clusters de CPU com carga ARM64 mista.
  - Leitura ao vivo dos trilhos do PMIC (`te_rail`) com tensão atual, limites, compensação térmica e travas cruzadas entre domínios.
  - Detalhes da bateria e histórico vitalício CISD da Samsung.
  - Controle instantâneo de **SIOP** (`ssrm.disable`) com reinício automático do SDHMS e detecção de estado pendente (`SiopSync`), além de **Bypass de Bateria** (Slate Mode).
  - **Qualidade do Silício** somente leitura (`te_asv`): grupos ASV do kernel, decodificação dos fusíveis OTP nos Exynos 2600 (`asv_s5e9965`), 2400 (`asv_s5e9945`), 1580 (`asv_s5e8855`) e 1480 (`asv_s5e8845`), conferência cruzada com ECT (`G3_ASVG`, `V*`, `M*`) e tabelas OPP do boot, além de compartilhamento direto de ficha PNG.
- **Sistema (Clocks e Governadores)**:
  - Sliders de faixa mínima/máxima por domínio de CPU e GPU com persistência por boot (`ClockRequests`) e indicação de teto térmico ou do sistema.
  - Seletor de governador de CPU e sub-governadores da `sgpu` (`conservative`, `interactive`, `profiler`, `static`), mantendo a GPU protegida dentro do `sgpu_governor` (governadores genéricos do devfreq causam kernel panic no driver `sgpu`).
- **Auto-Adapt e Log de Suporte**:
  - Adapta automaticamente os `.ko` embutidos no armazenamento privado do app (patch ELF64 de `vermagic` e CRCs KMI colhidos dos módulos oficiais do aparelho) e valida carga/descarga no kernel antes de liberar ajustes de hardware.
  - Compartilha logs em `.txt` diretamente pelo menu de compartilhamento do Android no Log de Suporte, Auto-Sweep, relatórios de interrupção e log de boot.
- **Painel Personalizável e Bilíngue**:
  - Interface em vidro fosco com cartões reordenáveis, osciloscópio 8-bit ao vivo (MHz × mV) da curva da GPU e localização completa em **inglês** (fallback padrão) e **português (BR)** seguindo automaticamente o idioma do sistema Android.

## Módulos de Kernel e Transparência dos Fontes

O ExyVolt utiliza quatro pequenos módulos de kernel GPL-2.0 (`te_asv`, `te_curve`, `te_gguard`, `te_rail`) adaptados a cada família de chip:

- **Exynos 2400 (`s5e9945`, `android14-6.1`)**, **Exynos 1580 (`s5e8855`, `android15-6.6`)** e **Exynos 1480 (`s5e8845`, `android14-6.1`)**: os fontes completos em C estão em [`kmod/s5e9945/`](kmod/s5e9945/), [`kmod/s5e8855/`](kmod/s5e8855/) e [`kmod/s5e8845/`](kmod/s5e8845/), junto com a receita de compilação fora da árvore ([`kmod/build.sh`](kmod/build.sh)) e o extrator de símbolos KMI ([`kmod/kmi_symvers.sh`](kmod/kmi_symvers.sh)).
- **Exynos 2600 (`s5e9965`, `android16-6.12`)**: atualmente acompanha apenas os binários `.ko` pré-compilados em [`app/src/main/assets/modules/android16-6.12/`](app/src/main/assets/modules/android16-6.12/); a paridade de fontes para `s5e9965` fica como trabalho futuro.

## Requisitos

- Aparelho Samsung Exynos com root (KernelSU / KernelSU Next, Magisk ou APatch)
- Android 14+ (API 34+)
- SoC Exynos e ramo GKI KMI compatíveis para ajustes de hardware (diagnósticos somente leitura funcionam em qualquer aparelho com root)

## Compilando a partir do Código-Fonte

### Pré-requisitos

- JDK 17 (`JAVA_HOME`)
- Android SDK (`ANDROID_HOME`, `compileSdk 35`)
- Gradle 8.x

### Build de Release e Testes Unitários

```bash
gradle :app:assembleRelease :app:testReleaseUnitTest
```

No Termux (compilação ARM64 direto no aparelho), informe o `aapt2` nativo do Termux:

```bash
export JAVA_HOME="$PREFIX/lib/jvm/java-17-openjdk"
export ANDROID_HOME="$HOME/android-sdk"
gradle :app:assembleRelease :app:testReleaseUnitTest \
  -Pandroid.aapt2FromMavenOverride="$PREFIX/bin/aapt2"
```

### Assinatura de Release

Para assinar builds de release com uma keystore dedicada, crie um arquivo `keystore.properties` (ignorado pelo Git) na raiz do repositório:

```properties
storeFile=/caminho/para/exyvolt-release.jks
storePassword=...
keyAlias=exyvolt
keyPassword=...
```

Quando `keystore.properties` não existe, o Gradle recorre à chave de debug para desenvolvimento local.

### Verificações Pré-Release e Retrace do R8

Execute o script de verificação de higiene do repositório (use `--with-tests` para rodar os testes unitários junto):

```bash
scripts/check.sh --with-tests
```

Os builds de release encolhem o código com R8 sem ofuscar (`-dontobfuscate`). Para traduzir números de linha de uma pilha de erro usando o `mapping.txt` do mesmo build:

```bash
J=$(find ~/.gradle/caches/modules-2 -name 'builder-8.7.3.jar' | head -1)
"$JAVA_HOME/bin/java" -cp "$J" com.android.tools.r8.retrace.Retrace \
  app/build/outputs/mapping/release/mapping.txt pilha.txt
```

## Documentação

- [Visão Geral da Arquitetura (EN)](docs/architecture.md)
- [Portando o ExyVolt para Novos Exynos (EN)](docs/porting-exynos.md)
- [Segurança e Proteção de Hardware (EN)](SECURITY.md)
- [Histórico de Mudanças (EN)](CHANGELOG.md)
- [Guia de Engenharia e Agentes (EN)](AGENTS.md)

## Licença

- O aplicativo Android ExyVolt é licenciado sob a **GNU General Public License v3.0** — veja [LICENSE](LICENSE).
- Os fontes dos módulos de kernel Linux em [`kmod/`](kmod/) são licenciados sob **GPL-2.0** (`SPDX-License-Identifier: GPL-2.0`).
