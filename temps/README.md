# LUMINANTS — Motion Lab

React + SVG, без видео, градиентов и сторонних анимационных библиотек.

```sh
cd temps
pnpm install
pnpm dev
```

В превью доступны повтор, пауза, перемотка, замедление до 0.25×, полноэкранный просмотр и тестирование размеров загрузчика и имитация потери/восстановления соединения. `pnpm build` создаёт статическое демо в `dist/`.

## Использование

Перенесите `src/LuminantsMotion.jsx`, `src/motion.js`, `src/geometry.js` и `src/reconnect.css` в React-проект.

```jsx
import { LuminantsEndScreen, LuminantsLoader, LuminantsReconnectOverlay } from './LuminantsMotion.jsx';

<LuminantsEndScreen />
<LuminantsLoader size={64} />
<LuminantsReconnectOverlay active={connectionLost} />
```

- End screen: 16:9, появление за 1.38 с, затем постоянный финальный кадр. Встречные диагональные импульсы, фиксация эмблемы, направляющие и последовательное раскрытие надписи. Для прозрачного фона: `background="transparent"`.
- Loader: бесшовный цикл 3.4 с, только иконка, прозрачный фон. `size` задаёт размер SVG в px.
- Reconnect overlay: тот же цикл с диагональными полосами на весь экран, затемнением и статусом. `active` управляет видимостью; `fullscreen={false}` привязывает оверлей к позиционированному родителю. `title` и `description` настраиваются. Компонент только отображает состояние: сетевой код приложения отвечает за реконнект, отключение игрового ввода и смену `active`.
- Все компоненты поддерживают `timeMs` для покадровой перемотки, `playing` для паузы встроенных часов, `className` и `style`. Повторить одноразовую анимацию можно сменой React `key`.
- Встроенные часы учитывают `prefers-reduced-motion`. При внешнем управлении временем это ответственность вызывающего компонента.

Контуры и цвета взяты из `../assets/Luminants_logo.svg`. Разделитель восстановлен по оригиналу.
