import { createRouter, createWebHistory } from 'vue-router';
import HomePage from './pages/HomePage.vue';
import ProjectPage from './pages/ProjectPage.vue';
import SetupPage from './pages/SetupPage.vue';

export const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/', component: HomePage },
    { path: '/projects/:id', component: ProjectPage, props: true },
    { path: '/setup', component: SetupPage },
  ],
});
