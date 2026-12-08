package com.autoqa.repository.service;

import com.autoqa.feature.entity.Feature;
import com.autoqa.feature.entity.FeatureSpecification;
import com.autoqa.feature.repository.FeatureRepository;
import com.autoqa.feature.repository.FeatureSpecificationRepository;
import com.autoqa.feature.service.FeatureParserService;
import com.autoqa.project.entity.Project;
import com.autoqa.project.repository.ProjectRepository;
import com.autoqa.testplan.entity.TestScenario;
import com.autoqa.testplan.repository.TestScenarioRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.returnsFirstArg;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class E2EScenarioGeneratorTest {
    @TempDir Path root;

    @Test
    void generatesEndToEndFlowsValidationAndSecurityChecksForExpoReactNativeApp() throws IOException {
        write("package.json", """
                {
                  "name": "hisaab",
                  "dependencies": {
                    "expo": "~54.0.31",
                    "react-native": "0.81.5",
                    "react-native-web": "^0.21.0"
                  }
                }
                """);
        write("src/navigation/index.tsx", """
                import React from 'react';
                import { NavigationContainer } from '@react-navigation/native';
                import { createStackNavigator } from '@react-navigation/stack';
                import { createBottomTabNavigator } from '@react-navigation/bottom-tabs';
                import LoginScreen from '../screens/auth/LoginScreen';
                import SignupScreen from '../screens/auth/SignupScreen';
                import DashboardScreen from '../screens/dashboard/DashboardScreen';
                import GroupsScreen from '../screens/groups/GroupsScreen';

                const RootStack = createStackNavigator();
                const AuthStack = createStackNavigator();
                const MainTab = createBottomTabNavigator();

                function AuthNavigator() {
                  return (
                    <AuthStack.Navigator>
                      <AuthStack.Screen name="Login" component={LoginScreen} />
                      <AuthStack.Screen name="Signup" component={SignupScreen} />
                    </AuthStack.Navigator>
                  );
                }

                function MainNavigator() {
                  return (
                    <MainTab.Navigator>
                      <MainTab.Screen name="Dashboard" component={DashboardScreen} />
                      <MainTab.Screen name="Groups" component={GroupsScreen} />
                    </MainTab.Navigator>
                  );
                }

                export default function Navigation() {
                  const isAuthenticated = false;
                  return (
                    <NavigationContainer>
                      <RootStack.Navigator>
                        {!isAuthenticated ? (
                          <RootStack.Screen name="Auth" component={AuthNavigator} />
                        ) : (
                          <RootStack.Screen name="Main" component={MainNavigator} />
                        )}
                      </RootStack.Navigator>
                    </NavigationContainer>
                  );
                }
                """);
        write("src/screens/auth/LoginScreen.tsx", """
                import React, { useState } from 'react';
                import { View, Text, TextInput, TouchableOpacity, Alert } from 'react-native';
                export default function LoginScreen({ navigation }: any) {
                  const [email, setEmail] = useState('');
                  const [password, setPassword] = useState('');
                  const handleLogin = async () => {
                    if (!email.includes('@')) { Alert.alert('Error', 'Please enter a valid email address'); return; }
                    if (!password) { Alert.alert('Error', 'Please enter your password'); return; }
                    dispatch(loginSuccess({ email }));
                  };
                  return (
                    <View>
                      <Text>Split expenses effortlessly</Text>
                      <TextInput placeholder="Enter your email" value={email} onChangeText={setEmail} keyboardType="email-address" />
                      <TextInput placeholder="Enter your password" value={password} onChangeText={setPassword} secureTextEntry={true} />
                      <TouchableOpacity onPress={handleLogin}><Text>Login</Text></TouchableOpacity>
                      <TouchableOpacity onPress={() => navigation.navigate('Signup')}><Text>Sign Up</Text></TouchableOpacity>
                    </View>
                  );
                }
                """);
        write("src/screens/auth/SignupScreen.tsx", """
                import React, { useState } from 'react';
                import { View, Text, TextInput, TouchableOpacity, Alert } from 'react-native';
                export default function SignupScreen() {
                  const [name, setName] = useState('');
                  const [email, setEmail] = useState('');
                  const [password, setPassword] = useState('');
                  const [confirm, setConfirm] = useState('');
                  const handleSignup = () => {
                    if (!name.trim()) { Alert.alert('Error', 'Please enter your full name'); return; }
                    if (!email.includes('@')) { Alert.alert('Error', 'Please enter a valid email address'); return; }
                    if (password.length < 6) { Alert.alert('Error', 'Password must be at least 6 characters'); return; }
                    if (password !== confirm) { Alert.alert('Error', 'Passwords do not match'); return; }
                  };
                  return (
                    <View>
                      <Text>Join Hisaab today</Text>
                      <TextInput placeholder="Enter your full name" value={name} onChangeText={setName} />
                      <TextInput placeholder="Enter your email" value={email} onChangeText={setEmail} />
                      <TextInput placeholder="Create a password" value={password} onChangeText={setPassword} secureTextEntry={true} />
                      <TextInput placeholder="Confirm your password" value={confirm} onChangeText={setConfirm} secureTextEntry={true} />
                      <TouchableOpacity onPress={handleSignup}><Text>Create Account</Text></TouchableOpacity>
                    </View>
                  );
                }
                """);
        write("src/screens/dashboard/DashboardScreen.tsx", """
                import React from 'react';
                import { View, Text } from 'react-native';
                export default function DashboardScreen() {
                  return <View><Text>Total Balance Overview</Text></View>;
                }
                """);
        write("src/screens/groups/GroupsScreen.tsx", """
                import React from 'react';
                import { View, Text } from 'react-native';
                export default function GroupsScreen() {
                  return <View><Text>Your Expense Groups</Text></View>;
                }
                """);

        String spec = new E2EScenarioGenerator().generate(root, "Hisaab");
        assertThat(spec)
                .contains("# Feature: Hisaab Smoke & Responsive")
                .contains("Resize viewport to 375x667")
                .contains("# Feature: Hisaab Screen Flows")
                .contains("App launches on the Login screen")
                .contains("Tapping 'Sign Up' on Login opens the Signup screen")
                .contains("Signing in through Login lands on the Dashboard screen")
                .contains("Signed-in user can open the Groups tab")
                .contains("# Feature: Hisaab Forms & Input Validation")
                .contains("Empty 'Login' form on Login screen is rejected (invalid input)")
                .contains("rejects an invalid email address")
                .contains("rejects a password shorter than 6 characters")
                .contains("rejects mismatched password confirmation")
                .contains("handles 300-character input without crashing")
                .contains("Script injection in 'Login' form on Login screen is not executed (XSS)")
                .contains("Valid 'Login' form on Login screen submission succeeds");

        // Verify FeatureParserService parses every generated scenario without errors
        var specs = mock(FeatureSpecificationRepository.class);
        var features = mock(FeatureRepository.class);
        var scenarios = mock(TestScenarioRepository.class);
        var projects = mock(ProjectRepository.class);
        UUID projectId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        when(projects.findByIdAndUserId(projectId, userId)).thenReturn(Optional.of(new Project()));
        when(specs.save(any(FeatureSpecification.class))).thenAnswer(returnsFirstArg());
        when(features.save(any(Feature.class))).thenAnswer(returnsFirstArg());

        new FeatureParserService(specs, features, scenarios, projects)
                .parseAndStore(projectId, userId, spec, "auto-detected-features.md", true);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<TestScenario>> captor = ArgumentCaptor.forClass(List.class);
        verify(scenarios).saveAll(captor.capture());
        assertThat(captor.getValue().size()).isGreaterThanOrEqualTo(15);
    }

    @Test
    void generatesWebRoutesFormsAndApiSecurityChecksForFullstackApp() throws IOException {
        write("frontend/package.json", "{\"dependencies\":{\"next\":\"15.0.0\"}}");
        write("frontend/next.config.ts", "export default {};");
        write("frontend/src/app/page.tsx", """
                import Link from 'next/link';
                export default function Home() {
                  return <main><h1>Welcome</h1><Link href="/contact">Contact Us</Link></main>;
                }
                """);
        write("frontend/src/app/contact/page.tsx", """
                export default function Contact() {
                  const handleSubmit = () => {
                    if (!email.includes('@')) return;
                  };
                  return (
                    <form onSubmit={handleSubmit}>
                      <input type="email" placeholder="Your email" required />
                      <button type="submit">Send Message</button>
                    </form>
                  );
                }
                """);
        write("backend/package.json", "{\"dependencies\":{\"express\":\"4.18.0\"}}");
        write("backend/server.js", """
                const express = require('express');
                const app = express();
                app.get('/api/items', (req, res) => res.json([]));
                app.post('/api/items', (req, res) => res.status(201).json({}));
                app.get('/api/admin', authenticate, (req, res) => res.json({}));
                """);

        String spec = new E2EScenarioGenerator().generate(root, "WebApp");
        assertThat(spec)
                .contains("# Feature: WebApp Smoke & Responsive")
                .contains("# Feature: WebApp Page Coverage")
                .contains("Page /contact loads and renders content")
                .contains("# Feature: WebApp Navigation")
                .contains("Clicking 'Contact Us' on / navigates to /contact")
                .contains("# Feature: WebApp Forms & Input Validation")
                .contains("Empty 'Send Message' form on /contact is rejected")
                .contains("# Feature: WebApp API Robustness & Security")
                .contains("Unknown API endpoint returns a 4xx client error")
                .contains("Unauthenticated GET /api/admin is rejected (auth required)")
                .contains("Invalid empty payload to POST /api/items does not cause a server error");
    }

    private void write(String file, String source) throws IOException {
        Path path = root.resolve(file);
        Files.createDirectories(path.getParent());
        Files.writeString(path, source);
    }
}
