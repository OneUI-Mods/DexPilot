# DexPilot

[日本語](../README.md) · [English](../README.en.md) · [한국어](README.ko.md) · [简体中文](README.zh-CN.md) · [繁體中文](README.zh-TW.md) · [Русский](README.ru.md) · **Português (Brasil)** · [Bahasa Indonesia](README.id.md) · [Türkçe](README.tr.md) · [Español](README.es.md)

DexPilot é um módulo Vector para dispositivos Galaxy com Android 17 (API 37) ou superior. Ele oferece controle detalhado sobre a otimização DEX na instalação e a compilação em segundo plano para equilibrar velocidade de instalação e desempenho em execução. Instale ou atualize a versão estável pelo [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) ou em [GitHub Releases](https://github.com/OneUI-Mods/DexPilot/releases/latest).

## Configuração

No Vector (libxposed API 102), ative o módulo, selecione Android System no escopo e recarregue o framework uma vez. Depois disso, alterne os modos diretamente na tela **Modo** do aplicativo.

## Recursos

- **Rápido** — Pula o dexopt durante instalações comuns e deixa a otimização posterior por conta do Android. Aplica-se à Google Play, outras lojas, APKs locais e ADB. A primeira abertura pode demorar um pouco mais.
- **Sem compilação antecipada** — Omite o dexopt na instalação e a compilação automática periódica em segundo plano.
- **Compilar após a instalação** — Pula o dexopt na instalação e compila o DEX principal em segundo plano assim que o Android confirma a instalação. Se uma nova instalação começar durante duas compilações paralelas, uma delas é pausada e retomada ao final. APKs sem código são ignorados. Com folga de CPU e temperatura, até dois apps são compilados simultaneamente respeitando o limite pós-instalação. Módulos que declaram hot reload automático do Vector e módulos API 102+ com ponto de entrada Java único compatíveis com hot reload manual ficam fora da fila.
- **Apps** — Mostra o status de dexopt da ABI principal dos apps instalados, com busca por nome/pacote e filtro por estado. **Compilar** solicita `speed` para o DEX principal do app; **Compilar apps parciais e não compilados** abrange todos eles independentemente de filtros. É possível interromper o lote após o app atual ou retomar o restante se o Android atingir o limite de tempo.
- **Notificações de compilação** — Exibem o progresso em tempo real. Lotes manuais mostram contagem concluída, app atual e botão para parar após o app atual; a compilação automática pós-instalação também mostra notificação (requer permissão de notificação).
- **Aceleração de registro em baixa carga** — Libera mais núcleos para a thread de registro de pacotes durante o registro quando o uso recente de CPU está baixo (ative na tela **Modo**).
- **Ignorar espera térmica de instalação** — Pula a espera de até 10 segundos que a Samsung adiciona antes da instalação quando o aparelho está quente (desativado por padrão).
- **Acelerar gravação de configurações de pacotes** — Combina gravações completas pendentes com a gravação de registro e copia o índice de intent filters em lote; reutiliza IDs de grupo de UIDs compartilhados e, quando a estrutura é compatível e as permissões não mudaram, reaproveita o resultado anterior (desativado por padrão).
- **Limites de CPU** — Limites independentes para instalação, pós-instalação e compilação em lote (Padrão ou até o total de núcleos online). Como usam perfis de prioridade do ART, também afetam outras tarefas do Android no mesmo perfil. Voltar tudo para Padrão restaura as propriedades originais. Os limites salvos são restaurados após reiniciar enquanto o módulo estiver ativo; ao atualizar de versões antigas, abra o app uma vez para migrar limites anteriores.
- **Material You** — Alterna instantaneamente o esquema Material 3 entre Dynamic Color baseado no papel de parede (ligado) e o tema azul padrão (desligado).
- **Licenças de código aberto** — Exibe em tela cheia o app e suas bibliotecas com busca por nome, licença ou ID e cópia do texto completo.

## Compatibilidade e proteção contra bootloop

O DexKit resolve dinamicamente os alvos de hook por recurso, ativando apenas os recursos cuja estrutura esperada foi verificada — sem checagens fixas de modelo ou hashes fixos de framework. Inicializações normais usam cache persistente; a reanálise ocorre apenas após atualizações de SO ou firmware. A biblioteca `xposed-runtime-kit` fornece proteção contra travamentos e desotimização.

A **Proteção contra bootloop** (`SystemServerCrashGuard`) pausa automaticamente todos os sete grupos de hooks se o `system_server` falhar ao iniciar três vezes seguidas em 600 segundos. Atualizar o módulo ou o sistema redefine a proteção automaticamente; também é possível redefinir manualmente em **Proteção contra bootloop → Redefinir proteção** no app para retomar no próximo reinício ou recarregamento.

## Idiomas suportados

A interface do aplicativo oferece suporte a 10 idiomas:

- 日本語 / English / 한국어 / 简体中文 / 繁體中文 / Русский / Português (Brasil) / Bahasa Indonesia / Türkçe / Español

Você pode escolher o idioma individualmente nas configurações de idioma por aplicativo do Android 13+ (**Configurações → Aplicativos → DexPilot → Idioma**).

## Requisitos, compilação e otimização

- **Requisitos** — Dispositivo Galaxy 64 bits (`arm64-v8a`) com Android 17 (API 37) ou superior (`minSdk 37` / `targetSdk 37`) e Vector (libxposed API 102)
- **Acesso root** — Necessário para a lista de apps e limites de CPU (que utilizam `resetprop`).
- **Ambiente de compilação** — Android SDK 37.2, Build Tools 37.0.0 e JDK 17+
- **APK enxuto** — A compilação de lançamento aplica compactação de código e recursos com R8, foca apenas em `arm64-v8a` e inclui somente os 10 idiomas suportados.

## Licença e links

[MIT License](../LICENSE) · [OneUI Mods](https://github.com/OneUI-Mods) · [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) · [GitHub Releases](https://github.com/OneUI-Mods/DexPilot/releases/latest) · [Issues](https://github.com/OneUI-Mods/DexPilot/issues)

## Apoie o desenvolvimento

Se este projeto é útil para você, considere apoiar meu trabalho pelo [GitHub Sponsors](https://github.com/sponsors/ryuya0124).

[![Apoie o desenvolvimento](https://img.shields.io/badge/Sponsor-EA4AAA?style=for-the-badge&logo=githubsponsors&logoColor=white)](https://github.com/sponsors/ryuya0124)
