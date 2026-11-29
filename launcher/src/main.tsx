import { createRoot } from 'react-dom/client';
import App from './App';
import './styles/luminants.tokens.css';
import './App.css';

const root = document.getElementById('root');
if (!root) throw new Error('Luminants root element is missing');

createRoot(root).render(<App />);
