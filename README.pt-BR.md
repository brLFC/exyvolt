[English](README.md) | Português (BR)

# ExyVolt

Gerenciador de tensão, frequência, governadores e energia/térmico para aparelhos Samsung Exynos com root, desenvolvido em Kotlin e Jetpack Compose.

> [!NOTE]
> **Estágio Beta (`0.0.8-beta`)**: o ExyVolt interage diretamente com tabelas de tensão DVFS (`fvmap`), políticas térmicas e módulos de kernel Exynos. Leia [SECURITY.md](SECURITY.md) antes de aplicar alterações de tensão ou térmico.

## Aparelhos e SoCs Suportados

O ExyVolt empacota módulos de kernel GKI específicos por SoC Exynos e ramo KMI do Android. Chips ainda não suportados conseguem executar diagnósticos somente leitura e gerar um log de suporte higienizado para facilitar o porte.

| SoC | Código | GKI KMI | GPU | Auto-Sweep | Trilhos do PMIC (`te_rail`) | Qualidade do Silício |
| --- | --- | --- | --- | --- | --- | --- |
| **Exynos 2600** | `s5e9965` | `android16-6.12` (KMI 6, 4k) | Xclipse 960 | CLDVFS ponto a ponto + 3D | Tabela de reguladores ESCA | ASV-G3 completo + fusíveis/OPP |
| **Exynos 2400** | `s5e9945` | `android14-6.1` (KMI 11) | Xclipse 940 | SegmentSweep por clock + 3D | Tensão pedida no ACPM + minlock | ASV completo + ECT `V*`/OPP |
| **Exynos 1580** | `s5e8855` | `android15-6.6` (KMI 8, 4k) | Xclipse 540 | SegmentSweep por clock + 3D | Tabela de reguladores ESCA | ASV completo (`+modify`) + ECT/OPP |
| **Exynos 1480** | `s5e8845` | `android14-6.1` (KMI 11) | Xclipse 530 | SegmentSweep por clock + 3D | Tensão pedida (`0x17E0`) + minlock | ASV completo (`+modify`) + ECT `V*`/OPP |

## Recursos

- **Curvas (teste da GPU e ajustes manuais)**:
  - Mede cada clock da GPU em passos de 6,25 mV até a parede de vazão do CLDVFS ou o primeiro erro (`PointSweep` no Exynos 2600; `SegmentSweep` interpolado nos Exynos 2400, 1580 e 1480), com kernel compute VALU/SFU/LDS cobrindo 100% das lanes e checksum 64-bit por amostra, seguido de validação 3D de 100% do framebuffer comparada a uma referência de fábrica.
  - Guardas multicamada verificam residência real por clock (`gpu_clock_stats` / `time_in_state`), teto térmico TMU e SIOP, integridade da `fvmap` ao vivo em SRAM, disparos do `te_gguard`, contadores somente leitura `gpu_info`, falhas `sgpu` incrementais no `dmesg`, `GLES32.glGetGraphicsResetStatus()`, piso dinâmico de Vmin por chip (`max(450 mV, bottomStockUv - 31,25 mV)`) e isolamento temporário de `/sys/kernel/gpu/gpu_max_clock` contra o HyPer/SDHMS (mantendo 100% das proteções de hardware TMU, AFM e `SMPL_WARN` ativas).
  - Sem curvas prontas embutidas: toda curva é medida no próprio aparelho e vinculada por impressão digital à tabela `fvmap` de fábrica.
  - `GuardTimeline` atribui travamentos atrasados do timeout da `sgpu` ao passo correto; `SweepCrash` detecta reinícios ou encerramentos no meio da varredura, coleta diagnósticos pós-boot (`reset_reason`, `boot_reset`, `last_kmsg`) e grava limites por clock para as próximas execuções.
  - Toda curva nova exige **confirmação em 15 segundos**. Se o tempo acabar, a curva anterior volta; se o Android encerrar o app antes disso, um processo root separado devolve CPU e GPU à tensão de fábrica em até 45 segundos. Curvas da GPU também armam o `te_gguard`, uma guarda via kprobe que restaura a tensão de fábrica da GPU *antes* de `amdgpu_device_gpu_recover` rodar.
  - **Revalidação Rápida da Fase 2 (~60 s)**: revalida uma `curva.txt` já salva usando o pipeline 3D completo (`Heavy3dBench` + `SweepGuards`, com até +5 passos de recuperação) sem repetir a Fase 1.
  - **Perfis**. Cada perfil salva as tensões ativas de cada cluster da CPU e da GPU, os limites de clock conhecidos, os governadores compatíveis da CPU, o subgovernador `sgpu` e o estado do SIOP por SoC. Confirme as curvas em até 15 segundos para aplicar os demais ajustes. Perfis antigos preservam as tensões atuais da CPU. Salve novamente para incluí-las. A importação, a exportação e o arquivo `curva.txt` continuam exclusivos da GPU.
  - Módulo opcional de boot para KernelSU / Magisk com **verificação de estabilidade de 10 minutos** (se o aparelho reiniciar até 10 minutos depois de aplicar a curva, os próximos boots pulam a curva até você zerar o contador; o Android inicia normalmente, e o undervolt manual de CPU nunca é aplicado no boot).
- **Silicon DNA e Mapa de Eficiência Multi-Clock**:
  - Mede a economia real da curva gerada pelo Sweep no clock escolhido pelo usuário (incluindo clocks interpolados nos Exynos 2400/1580, ou escolha automática proporcional à faixa segura) usando carga 3D de rasterização pura adaptada por tier (Deferred PBR, sombras suaves, luzes dinâmicas clusterizadas, Compute e Bloom — `1152p`/24 luzes nas Xclipse 960/940 calibradas no envelope ~12–13 W do 3DMark Wild Life Extreme; `1080p`/20 luzes nas Xclipse 540/530), 8 blocos alternados A-B-B-A com integração por bordas do fuel gauge, filtro simétrico de surtos externos, telemetria de CPU por segmento, resfriamento automático entre blocos (com guarda térmica de software em 88 °C), temperatura pareada Fábrica → Curva, intervalo de confiança de 95% (t de Student) e compartilhamento da ficha `.png` + log `.txt` por bloco.
  - **Mapa de Eficiência**: mede automaticamente até 3 clocks bem espaçados em ordem **Alto → Médio → Baixo** (testando o clock máximo primeiro com o chassi frio, com resfriamento adaptativo até ≤52 °C entre clocks, 4 blocos A-B-B-A cada) e compartilha um cartão PNG 1080×1350 com gráfico de barras + log `.txt` consolidado.
  - Usa o contador de carga de 32 bits do fuel gauge MAX77775 (`QH:QL`) quando disponível, com fallback para a corrente amostrada do driver (`s2mf301`), e compartilha fichas PNG 1080×1350 localizadas direto pelo menu de compartilhamento do Android.
- **Monitor (Energia e Chip)**:
  - Estimativas de potência por bloco em tempo real (~1 s) alinhadas à energia da bateria integrada em hardware (contador de carga `QH:QL` do MAX77775 nos Exynos 2600/2400, média trapezoidal no ADC nos Exynos 1580/1480), atribuição contínua por conservação de energia invariante à escala do Device Tree (`SocAttribution`) com linha de base viva compensada pelo brilho da tela, utilização de GPU sem IFPO nos Exynos 2400/1480, corrente de trilho corrigida pelo rendimento do PMIC, calibração opcional dos clusters de CPU com carga ARM64 mista e **gráficos Sparklines ao vivo de 60 s** com exportação CSV. A estimativa da GPU pondera o produto da frequência pelo quadrado da tensão pelo tempo em cada estado. O consumo de cada bloco é estimado sem medição direta individual.
  - Leitura ao vivo dos trilhos do PMIC (`te_rail`) com tensão atual, limites, compensação térmica e travas cruzadas entre domínios.
  - Detalhes da bateria e histórico vitalício CISD da Samsung.
  - **SIOP e carga**. O interruptor mostra a configuração do serviço da Samsung. O ExyVolt verifica a pasta do serviço e confere o ajuste salvo após o reinício do SDHMS. Quando a leitura falha, o painel mostra Indisponível. A pausa na carga (Slate Mode) tem um controle separado.
  - **Qualidade do Silício** somente leitura (`te_asv`): grupos ASV do kernel, decodificação dos fusíveis OTP nos Exynos 2600 (`asv_s5e9965`), 2400 (`asv_s5e9945`), 1580 (`asv_s5e8855`) e 1480 (`asv_s5e8845`), conferência cruzada com ECT (`G3_ASVG`, `V*`, `M*`) e tabelas OPP do boot, além de compartilhamento direto de ficha PNG.
- **Clocks e governadores**:
  - Sliders de faixa mínima/máxima por domínio de CPU e GPU com persistência por boot (`ClockRequests`) e indicação de teto térmico ou do sistema.
  - Seletor de governador de CPU e sub-governadores da `sgpu` (`conservative`, `interactive`, `profiler`, `static`), mantendo a GPU protegida dentro do `sgpu_governor` (governadores genéricos do devfreq causam kernel panic no driver `sgpu`).
- **Auto-Adapt e Log de Suporte**:
  - Adapta automaticamente os `.ko` embutidos no armazenamento privado do app (patch ELF64 de `vermagic` e CRCs KMI colhidos dos módulos oficiais do aparelho) e valida carga/descarga no kernel antes de liberar ajustes de hardware.
  - Compartilha logs em `.txt` diretamente pelo menu de compartilhamento do Android no Log de Suporte, Auto-Sweep, relatórios de interrupção e log de boot.
- **Painel Personalizável e Bilíngue**:
  - Toque em Editar no Painel para organizar os itens. Perfis mostra o estado das tensões de CPU e GPU e permite aplicar o perfil direto na lista. Padrão de fábrica restaura as tensões e os limites de clock de ambas. A chave da GPU no Painel preserva a tensão da CPU. Use Curvas para o Auto-Sweep e os ajustes manuais, Monitor para consumo e dados do chip, e Clocks para limites e governadores. As placas de informação explicam cada seção. Os temas claro e escuro também se aplicam aos relatórios PNG. Disponível em inglês e português brasileiro.

## Módulos de Kernel e Transparência dos Fontes

O ExyVolt utiliza quatro pequenos módulos de kernel GPL-2.0 (`te_asv`, `te_curve`, `te_gguard`, `te_rail`) adaptados a cada família de chip:

- **Exynos 2600 (`s5e9965`, `android16-6.12`)**, **Exynos 2400 (`s5e9945`, `android14-6.1`)**, **Exynos 1580 (`s5e8855`, `android15-6.6`)** e **Exynos 1480 (`s5e8845`, `android14-6.1`)**: os fontes completos GPL-2.0 em C estão em [`kmod/s5e9965/`](kmod/s5e9965/), [`kmod/s5e9945/`](kmod/s5e9945/), [`kmod/s5e8855/`](kmod/s5e8855/) e [`kmod/s5e8845/`](kmod/s5e8845/), junto com a receita de compilação fora da árvore ([`kmod/build.sh`](kmod/build.sh)) e o extrator de símbolos KMI ([`kmod/kmi_symvers.sh`](kmod/kmi_symvers.sh)).
- **SoCs futuros (`s5e9955` Exynos 2500 / `s5e9925` Exynos 2200)**: reconhecidos com segurança em modo somente leitura para orientar a exportação do Log de Suporte sem carregar módulos estrangeiros (veja [`docs/porting-exynos.md`](docs/porting-exynos.md)).

## Requisitos

- Aparelho Samsung Exynos com root (KernelSU / KernelSU Next, Magisk ou APatch)
- Android 14+ (API 34+)
- SoC Exynos e ramo GKI KMI compatíveis para ajustes de hardware (diagnósticos somente leitura funcionam em qualquer aparelho com root)

## Compilando a partir do Código-Fonte

Estes passos são para um computador x86-64 com Linux ou Windows.

### Pré-requisitos

- [JDK 17](https://adoptium.net/temurin/releases/?version=17)
- Android SDK, pelo [Android Studio](https://developer.android.com/studio) ou pelas ferramentas de linha de comando, com `platforms;android-35` e `build-tools;34.0.0`
- [Gradle](https://gradle.org/install/) 9.9 ou mais novo no `PATH` (o CI usa o 9.9.3; o repositório não tem wrapper)
- Git

Se usar as ferramentas de linha de comando, instale os pacotes do SDK e aceite as licenças:

```bash
sdkmanager "platforms;android-35" "build-tools;34.0.0"
sdkmanager --licenses
```

### Linux

Ajuste os dois caminhos conforme a sua instalação:

```bash
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
export ANDROID_HOME="$HOME/Android/Sdk"

git clone https://github.com/brLFC/exyvolt.git
cd exyvolt
gradle :app:assembleRelease :app:testReleaseUnitTest
```

### Windows (PowerShell)

Ajuste os dois caminhos conforme a sua instalação:

```powershell
$env:JAVA_HOME = "C:\Program Files\Java\jdk-17"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"

git clone https://github.com/brLFC/exyvolt.git
cd exyvolt
gradle :app:assembleRelease
```

Alguns testes unitários executam scripts de shell Unix. Para rodar `:app:testReleaseUnitTest` no Windows, use o WSL e siga os passos do Linux.

### Instalando o seu Build

O APK fica em `app/build/outputs/apk/release/app-release.apk`. Com a depuração USB ativada:

```bash
adb install -r app/build/outputs/apk/release/app-release.apk
```

O Android não instala o seu build por cima de um APK oficial, porque as chaves de assinatura são diferentes. Desinstale o oficial antes, o que apaga as curvas e as configurações do app.

### Assinatura de Release

Para assinar builds de release com uma keystore dedicada, crie um arquivo `keystore.properties` (ignorado pelo Git) na raiz do repositório:

```properties
storeFile=/caminho/para/exyvolt-release.jks
storePassword=...
keyAlias=exyvolt
keyPassword=...
```

No Windows, escreva o caminho com barras normais (`C:/chaves/exyvolt-release.jks`). Quando `keystore.properties` não existe, o Gradle recorre à chave de debug para desenvolvimento local.

### Verificações Pré-Release e Retrace do R8

Execute o script de verificação de higiene do repositório no Linux ou no WSL (use `--with-tests` para rodar os testes unitários junto):

```bash
scripts/check.sh --with-tests
```

Os builds de release encolhem o código com R8 sem ofuscar (`-dontobfuscate`). Para traduzir números de linha de uma pilha de erro usando o `mapping.txt` do mesmo build:

```bash
J=$(find ~/.gradle/caches/modules-2 -name 'builder-8.7.3.jar' | head -1)
"$JAVA_HOME/bin/java" -cp "$J" com.android.tools.r8.retrace.Retrace \
  app/build/outputs/mapping/release/mapping.txt pilha.txt
```

Para compilar no próprio celular com o Termux (ARM64), veja o [AGENTS.md](AGENTS.md#3-build-test--local-release-commands).

## Documentação

- [Visão Geral da Arquitetura (EN)](docs/architecture.md)
- [Portando o ExyVolt para Novos Exynos (EN)](docs/porting-exynos.md)
- [Segurança e Proteção de Hardware (EN)](SECURITY.md)
- [Histórico de Mudanças (EN)](CHANGELOG.md)
- [Guia de Engenharia e Agentes (EN)](AGENTS.md)

## Licença

- O aplicativo Android ExyVolt é licenciado sob a **GNU General Public License v3.0** — veja [LICENSE](LICENSE).
- Os fontes dos módulos de kernel Linux em [`kmod/`](kmod/) são licenciados sob **GPL-2.0** (`SPDX-License-Identifier: GPL-2.0`).
